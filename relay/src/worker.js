import { parseAuthorization, verifyParentAuthorization, verifyParentRemoval, verifyChildAuthorization, capabilityHash, sameHash, digest } from './protocol.js';
import { DurableObject } from 'cloudflare:workers';

const TTL = 7 * 24 * 60 * 60 * 1000;
const REGISTRATION_TTL = 90 * 24 * 60 * 60 * 1000;
// A phone resends a record for at most 7 days after queuing it (FamilyEvidence.kt), so its last copy comes before this deadline. The
// packet's content-free line stays 3 days longer for a phone whose clock was set back: 10 days in all.
const LIFETIME_GRACE = 3 * 24 * 60 * 60 * 1000;
// A new room is on trial until a child has joined and it has been in use for a day. An idle trial room is removed without a trace:
// its parent phone opens it again at its next login. Rooms registered before this field existed are never on trial.
const TRIAL = 24 * 60 * 60 * 1000;
const UNJOINED_IDLE = 2 * 24 * 60 * 60 * 1000;
const TRIAL_IDLE = 14 * 24 * 60 * 60 * 1000;
const MAX_QUEUE = 512;
const WINDOW = 8;
// Per-room buffered ordinary-data writes per UTC day. A real family buffers a few hundred frames a day at most.
// Only `data` is budgeted: the app keeps a refused data frame on the phone and carries on, whereas any other
// class answered with a long retry would make the app close the socket and back off for hours.
const DAY = 86_400_000;
const DAILY_DATA_BUDGET = 2000;
// New packet ids per sending role (parent, child) per UTC day, forwarded or buffered: each leaves a packet_lifetimes row for
// TTL + LIFETIME_GRACE. Per role, so one phone can never spend the other's. A phone's data is refused once its new ids that
// day reach 5 000; its alerts, receipts and controls are refused only at 8 000. A real family sends a few hundred a day.
const DAILY_NEW_IDS = 8_000;
const DAILY_NEW_DATA_IDS = 5_000;
// Until a child joins, a room only ever holds pairing records and a few parent commands.
const UNJOINED_NEW_IDS = 200;
// Frames that move no new record (repeats, replays, refused or unreadable frames), per role. A phone sends at most ten frames a
// second, 36 000 an hour, so no phone reaches this however many records it still has to repeat.
const HOUR = 3_600_000;
const FRAMES_PER_SECOND = 200;
const IDLE_FRAMES_PER_HOUR = 40_000;
// Expired id lines removed per timed wake, at least an hour apart: weeks of them must not use up a shared day of row writes.
const LINES_PER_WAKE = 500;
// Logins that write: a proof is remembered this long, and at most this many are remembered per role.
const LOGIN_WINDOW = 10 * 60_000;
const LOGINS_PER_WINDOW = 128;
const ranks = { control: '0', receipt: '1', urgent: '2', data: '3' };
const encoder = new TextEncoder();
class AccessDenied extends Error {}
class TooManyLogins extends Error {}
const table = role => role === 'parent' ? 'parent_inbox' : 'child_inbox';
const peerRole = role => role === 'parent' ? 'child' : 'parent';
const prefix = role => role === 'parent' ? 'p' : 'c';
const json = (status, code, delay = 60_000) => Response.json({ error: { code, retry_after_ms: delay } }, {
  status, headers: { 'Cache-Control': 'no-store', 'Retry-After': String(Math.ceil(delay / 1000)) },
});
const send = (socket, message) => socket.send(JSON.stringify(message));
const verifyParent = (request, auth, room) => (request.method === 'DELETE' ? verifyParentRemoval : verifyParentAuthorization)(auth, room);

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    // Body must stay exactly this: scripts/relay-config.py --probe (CI) compares the whole object. Features are in `ready`.
    if (request.method === 'GET' && url.pathname === '/health' && !url.search) {
      return Response.json({ service: 'ig-guard-relay', protocol: 1 }, { headers: { 'Cache-Control': 'no-store' } });
    }
    const match = /^\/v1\/rooms\/([a-f0-9]{64})$/.exec(url.pathname);
    if (!match || url.search) return json(404, 'not_found');
    if (request.method !== 'DELETE' && (request.method !== 'GET' || request.headers.get('Upgrade')?.toLowerCase() !== 'websocket')) return json(426, 'websocket_required');
    try {
      const auth = parseAuthorization(request.headers.get('Authorization'));
      if (auth.room !== match[1] || (request.method === 'DELETE' && auth.role !== 'parent')) return json(401, 'unauthorized');
      if (auth.role === 'parent') await verifyParent(request, auth, match[1]);
      else if (auth.v === 2) await verifyChildAuthorization(auth, match[1]);
      else if (typeof auth.capability !== 'string' || !/^[A-Za-z0-9_-]{43}$/.test(auth.capability)) return json(401, 'unauthorized');
    } catch (error) { return json(401, error?.message === 'stale_time' ? 'stale_time' : 'unauthorized'); }
    try {
      return await env.FAMILIES.get(env.FAMILIES.idFromName(match[1])).fetch(request);
    } catch { return json(503, 'relay_unavailable'); }
  },
};

/** Ciphertext mailboxes only. Parent authority remains the phone's signing key. */
export class FamilyRoom extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.ctx = ctx;
    this.sql = ctx.storage.sql;
    this.schemaReady = false;
    this.registering = false;
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair('ping', 'pong'));
  }

  // Storage is created only after a parent proof is verified, so unauthenticated requests to
  // arbitrary room ids write nothing. Reading sqlite_master does not create anything.
  hasSchema() {
    if (this.schemaReady) return true;
    const present = this.sql.exec("SELECT 1 FROM sqlite_master WHERE type='table' AND name='metadata'").toArray().length > 0;
    // Never cache while the registration transaction runs: it may still roll back.
    if (present && !this.registering) {
      // Rooms registered before lifetimes existed have storage but not this table; a room with no storage still gets nothing.
      this.sql.exec('CREATE TABLE IF NOT EXISTS packet_lifetimes (id TEXT PRIMARY KEY, digest TEXT NOT NULL, kind TEXT NOT NULL, expires INTEGER NOT NULL) WITHOUT ROWID');
      this.sql.exec('CREATE INDEX IF NOT EXISTS packet_lifetimes_expires ON packet_lifetimes(expires)');
      this.schemaReady = true;
    }
    return present;
  }

  ensureSchema() {
    if (this.hasSchema()) return;
    this.sql.exec('CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID');
    this.sql.exec('CREATE TABLE IF NOT EXISTS packet_lifetimes (id TEXT PRIMARY KEY, digest TEXT NOT NULL, kind TEXT NOT NULL, expires INTEGER NOT NULL) WITHOUT ROWID');
    this.sql.exec('CREATE INDEX IF NOT EXISTS packet_lifetimes_expires ON packet_lifetimes(expires)');
    for (const name of ['parent_inbox', 'child_inbox']) {
      this.sql.exec(`CREATE TABLE IF NOT EXISTS ${name} (id TEXT PRIMARY KEY, wire TEXT NOT NULL, digest TEXT NOT NULL, kind TEXT NOT NULL, expires INTEGER NOT NULL) WITHOUT ROWID`);
    }
  }

  metadata() {
    if (!this.hasSchema()) return null;
    const row = this.sql.exec("SELECT value FROM metadata WHERE key='owner'").toArray()[0];
    return row ? JSON.parse(row.value) : null;
  }

  // A deleted or expired room is never usable again: this content-free marker is the only thing kept, and it has no expiry.
  // A room no child ever joined keeps its marker for TRIAL_IDLE only; its value is then `trial:<until>`.
  marker() {
    return this.hasSchema() ? this.sql.exec("SELECT value FROM metadata WHERE key='retired'").toArray()[0]?.value : undefined;
  }

  retired() {
    return this.marker() !== undefined;
  }

  retire() {
    const unjoined = this.metadata()?.trial?.joined === false;
    this.ctx.storage.transactionSync(() => {
      for (const inbox of ['parent_inbox', 'child_inbox', 'packet_lifetimes']) this.sql.exec(`DELETE FROM ${inbox}`);
      this.sql.exec('DELETE FROM metadata');
      this.sql.exec("INSERT INTO metadata(key,value) VALUES('retired',?)", unjoined ? `trial:${Date.now() + TRIAL_IDLE}` : '1');
    });
    for (const peer of this.ctx.getWebSockets()) {
      try { peer.close(1000, 'Room retired'); } catch { /* Already closed. */ }
    }
  }

  /** When everything about this room may go without a marker, or null for a room that is not on trial. */
  trialEnd() {
    const marker = this.marker();
    if (marker !== undefined) return marker.startsWith('trial:') ? Number(marker.slice(6)) : null;
    const owner = this.metadata();
    if (!owner?.trial) return null;
    if (owner.trial.joined) return owner.last_active + TRIAL_IDLE;
    // Commands may wait here for a child that is offline for days; they keep the room until their own deadline.
    const waiting = this.sql.exec('SELECT MAX(expires) AS expiry FROM child_inbox').one().expiry ?? 0;
    return Math.max(owner.last_active + UNJOINED_IDLE, waiting);
  }

  /** A phone that is still connected keeps its room, however quiet it is. */
  async dropIdleTrial() {
    const end = this.trialEnd();
    if (end === null || !(end <= Date.now())) return; // an unreadable date never deletes
    if (this.ctx.getWebSockets().some(s => s.readyState === 1)) { this.touch(); return; }
    await this.ctx.storage.deleteAll();
    this.schemaReady = false;
  }

  cleanupRegistration() {
    const now = Date.now(), owner = this.metadata();
    if (owner && owner.last_active === undefined) {
      // Existing registrations get a full idle period when this schema is first adopted.
      this.sql.exec("UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify({ ...owner, last_active: now }));
    } else if (owner && owner.last_active + REGISTRATION_TTL <= now) this.retire();
  }

  active(socket) {
    this.cleanupRegistration();
    const owner = this.metadata(), state = socket.deserializeAttachment();
    return Boolean(owner && state && owner.epoch === state.epoch && socket.readyState === 1);
  }

  touch() {
    const owner = this.metadata(), now = Date.now();
    if (!owner || now - owner.last_active < 60_000) return;
    this.sql.exec("UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify({ ...owner, last_active: now, trial: this.trialNow(owner) }));
  }

  trialNow({ trial }) {
    return trial?.joined && Date.now() - trial.since >= TRIAL ? undefined : trial;
  }

  /** Remembers a login proof so that it works once. No await between this check and the commit. */
  spendNonce(list, auth) {
    const now = Date.now(), live = (list ?? []).filter(n => n[1] >= now);
    if (live.some(n => n[0] === auth.nonce)) throw new AccessDenied();
    if (live.length >= LOGINS_PER_WINDOW) throw new TooManyLogins();
    return [...live, [auth.nonce, Math.max(auth.ts_ms + 120_000, now + LOGIN_WINDOW)]];
  }

  // The hourly count of frames that moved nothing belongs to the role, not to one connection: it is carried over a reconnect.
  frameCounts() {
    return this.hasSchema() ? JSON.parse(this.sql.exec("SELECT value FROM metadata WHERE key='frames'").toArray()[0]?.value ?? '{}') : {};
  }

  keepFrameCount(state) {
    // A room that is gone keeps nothing.
    if (!state?.idleCount || this.metadata()?.epoch !== state.epoch) return;
    this.sql.exec("INSERT OR REPLACE INTO metadata(key,value) VALUES('frames',?)",
      JSON.stringify({ ...this.frameCounts(), [state.role]: { at: state.idleAt, count: state.idleCount } }));
  }

  async fetch(request) {
    const room = new URL(request.url).pathname.split('/').at(-1);
    let auth;
    try {
      auth = parseAuthorization(request.headers.get('Authorization'));
      if (auth.room !== room) return json(401, 'unauthorized');
      if (request.method === 'DELETE' && auth.role !== 'parent') return json(401, 'unauthorized');
      if (auth.role === 'parent') await verifyParent(request, auth, room);
      // Before any room state is read: a child proof that does not verify touches nothing.
      else if (auth.v === 2) await verifyChildAuthorization(auth, room);
    } catch (error) { return json(401, error?.message === 'stale_time' ? 'stale_time' : 'unauthorized'); }
    let earlier;
    try {
      await this.dropIdleTrial();
      this.cleanupRegistration();
      if (this.retired()) {
        // A valid signing proof is required even for an idempotent purge acknowledgment.
        if (request.method === 'DELETE') return new Response(null, { status: 204, headers: { 'Cache-Control': 'no-store' } });
        return json(410, 'room_retired', REGISTRATION_TTL);
      }
      if (auth.role === 'parent') {
        // No await between replay check and commit: concurrent upgrades cannot spend a nonce twice.
        this.registering = true;
        try {
        this.ctx.storage.transactionSync(() => {
          this.ensureSchema();
          const owner = this.metadata();
          if (owner && (owner.public_key !== auth.public_key || owner.scope !== auth.scope || !sameHash(owner.capability_hash, auth.capability_hash))) throw new AccessDenied();
          const nonces = this.spendNonce(owner?.nonces, auth);
          const trial = owner ? this.trialNow(owner) : { since: Date.now(), joined: false };
          // A v1 parent keeps the child lock; only a v2 parent proof sets or replaces child_key.
          const childKey = auth.v === 2 ? auth.child_key : owner?.child_key;
          this.sql.exec("INSERT OR REPLACE INTO metadata(key,value) VALUES('owner',?)", JSON.stringify({
            public_key: auth.public_key, scope: auth.scope, capability_hash: auth.capability_hash, nonces,
            last_active: Date.now(), epoch: owner ? owner.epoch : crypto.randomUUID(),
            ...(trial ? { trial } : {}), ...(childKey ? { child_key: childKey } : {}), ...(owner?.child_nonces ? { child_nonces: owner.child_nonces } : {}),
          }));
        });
        this.schemaReady = true; // only after the transaction committed
        } finally { this.registering = false; }
        if (auth.v === 2) {
          for (const child of this.ctx.getWebSockets('child')) {
            if (child.deserializeAttachment()?.child_key !== auth.child_key) child.close(1000, 'Child key replaced');
          }
        }
      } else {
        const owner = this.metadata();
        if (!owner) return json(409, 'parent_not_registered', 15_000);
        // A locked room answers anything but its own child key here, before the code below can replace the proven socket.
        if (owner.child_key && (auth.v !== 2 || auth.child_key !== owner.child_key)) return json(401, 'unauthorized');
        if (owner.scope !== auth.scope || typeof auth.capability !== 'string' || !/^[A-Za-z0-9_-]{43}$/.test(auth.capability) ||
            !sameHash(owner.capability_hash, await capabilityHash(auth.capability))) return json(401, 'unauthorized');
        // Hashing yields; a concurrent parent purge, lock or key replacement must win over an in-flight child upgrade.
        const current = this.metadata();
        if (current?.epoch !== owner.epoch || this.retired()) return json(410, 'room_retired', REGISTRATION_TTL);
        if (current?.child_key !== owner.child_key) return json(401, 'unauthorized');
        // Not locked yet: a child with a key waits for its parent rather than evicting the socket in use.
        if (auth.v === 2 && !current.child_key) return json(409, 'child_key_not_registered', 15_000);
        if (auth.v === 2) {
          // No await between replay check and commit, as for the parent; only verified proofs reach this.
          this.ctx.storage.transactionSync(() => {
            const latest = this.metadata();
            const childNonces = this.spendNonce(latest.child_nonces, auth);
            this.sql.exec("UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify({ ...latest, child_nonces: childNonces }));
          });
        }
        const joined = this.metadata();
        if (joined.trial && !joined.trial.joined) {
          this.sql.exec("UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify({ ...joined, trial: { since: Date.now(), joined: true } }));
        }
        this.touch();
      }
      if (request.method !== 'DELETE') {
        earlier = this.frameCounts()[auth.role];
        for (const old of this.ctx.getWebSockets(auth.role)) {
          const state = old.deserializeAttachment();
          if (state?.idleCount > (earlier?.at === state?.idleAt ? earlier.count : 0)) earlier = { at: state.idleAt, count: state.idleCount };
        }
        const wait = (earlier?.at ?? 0) + HOUR - Date.now();
        if (wait <= 0) earlier = undefined;
        else if (earlier.count > IDLE_FRAMES_PER_HOUR) return json(429, 'rate_limited', Math.min(wait, HOUR));
      }
    } catch (error) {
      if (error instanceof TooManyLogins) return json(429, 'rate_limited');
      return error instanceof AccessDenied ? json(401, 'unauthorized') : json(503, 'relay_unavailable');
    }

    this.cleanupExpired();
    if (request.method === 'DELETE') {
      this.retire();
      await this.ensureAlarm();
      return new Response(null, { status: 204, headers: { 'Cache-Control': 'no-store' } });
    }
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    // The current app supports one parent and one child endpoint in a family.
    for (const old of this.ctx.getWebSockets(auth.role)) old.close(1000, 'Replaced by authenticated reconnect');
    this.ctx.acceptWebSocket(server, [auth.role]);
    server.serializeAttachment({ role: auth.role, epoch: this.metadata().epoch, inFlight: [], rateAt: Date.now(), rateCount: 0, frameCount: 0,
      idleAt: earlier?.at ?? Date.now(), idleCount: earlier?.count ?? 0,
      child_key: auth.role === 'child' && auth.v === 2 ? auth.child_key : null });
    send(server, { type: 'ready', protocol: 1, role: auth.role, peer_online: Boolean(this.peer(auth.role)), features: ['child_proof'] });
    const peer = this.peer(auth.role);
    if (peer) send(peer, { type: 'peer', online: true });
    this.pump(server);
    await this.ensureAlarm();
    return new Response(null, { status: 101, webSocket: client });
  }

  peer(role) {
    return this.ctx.getWebSockets(peerRole(role)).find(s => s.readyState === 1);
  }

  async webSocketMessage(socket, raw) {
    const state = socket.deserializeAttachment();
    if (!state || socket.readyState !== 1) return;
    let packet;
    // `[]` is not a packet either: both are answered as invalid below.
    try { packet = typeof raw === 'string' && encoder.encode(raw).length <= 6144 ? JSON.parse(raw) : null; } catch { packet = null; }
    const now = Date.now();
    if (now - state.rateAt >= 1000) { state.rateAt = now; state.rateCount = 0; state.frameCount = 0; }
    if (now - (state.idleAt ?? 0) >= HOUR) { state.idleAt = now; state.idleCount = 0; }
    // Counted before any storage is read. Never prevent a receiver from consuming its bounded in-flight window.
    if (!(packet?.type === 'consume' && state.inFlight.includes(packet.id))) {
      state.frameCount = (state.frameCount ?? 0) + 1; state.idleCount = (state.idleCount ?? 0) + 1;
      if (state.frameCount > FRAMES_PER_SECOND || state.idleCount > IDLE_FRAMES_PER_HOUR) {
        socket.serializeAttachment(state);
        this.keepFrameCount(state);
        socket.close(1008, 'Too many messages');
        return;
      }
      socket.serializeAttachment(state);
    }
    if (!this.active(socket)) return;
    try {
      if (!packet || typeof packet !== 'object' || Array.isArray(packet)) throw new Error('invalid_packet');
      this.touch();
      // Throttle producers.
      if (packet.type === 'publish' && ++state.rateCount > 60) { send(socket, { type: 'error', id: packet.id, code: 'rate_limited', retry_after_ms: 1000 }); return; }
      socket.serializeAttachment(state);
      if (packet.type === 'publish') {
        // A new record is bounded by the daily budget instead.
        if (await this.publish(socket, packet)) { const after = socket.deserializeAttachment(); after.idleCount--; socket.serializeAttachment(after); }
      }
      else if (packet.type === 'consume') this.consume(socket, packet);
      else if (packet.type === 'replay' && Object.keys(packet).length === 1) {
        this.pump(socket);
        send(socket, { type: 'replay_complete' });
      } else throw new Error('invalid_packet');
    } catch (error) {
      const code = ['invalid_packet','invalid_consumption'].includes(error.message) ? error.message : 'relay_unavailable';
      try { send(socket, { type: 'error', code, retry_after_ms: 60_000 }); } catch { /* Phone retains its source outbox. */ }
    }
  }

  /** Resolves to true only when the packet was new and was taken. */
  async publish(socket, packet) {
    if (Object.keys(packet).length !== 4 || typeof packet.id !== 'string' || !/^[A-Za-z0-9:_-]{1,200}$/.test(packet.id) ||
        !Object.hasOwn(ranks, packet.kind) || typeof packet.wire !== 'string' || encoder.encode(packet.wire).length >= 4096) throw new Error('invalid_packet');
    let envelope;
    try { envelope = JSON.parse(packet.wire); } catch { throw new Error('invalid_packet'); }
    if (!envelope || Object.keys(envelope).length !== 1 || typeof envelope.e2ee !== 'string' || !/^[A-Za-z0-9+/]+={0,2}$/.test(envelope.e2ee) ||
        envelope.e2ee.length % 4 !== 0 || atob(envelope.e2ee).length < 28) throw new Error('invalid_packet');
    const role = socket.deserializeAttachment().role;
    const target = peerRole(role);
    const localHash = await digest(packet.id);
    const key = prefix(target) + ranks[packet.kind] + localHash;
    const bodyHash = await digest(packet.wire);
    if (!this.active(socket)) return;
    const inbox = table(target);
    let existing;
    let full = false;
    let budget = false;
    let forwarded = false;
    let expired = false;
    let fresh = false;
    this.ctx.storage.transactionSync(() => {
      const keys = Object.values(ranks).map(rank => prefix(target) + rank + localHash);
      existing = this.sql.exec(`SELECT id,digest FROM ${inbox} WHERE id IN (?,?,?,?)`, ...keys).toArray()[0];
      const lifetimeId = prefix(target) + localHash;
      let lifetime = this.sql.exec('SELECT digest,kind,expires FROM packet_lifetimes WHERE id=?', lifetimeId).toArray()[0];
      if (lifetime && (lifetime.digest !== bodyHash || lifetime.kind !== packet.kind)) {
        existing = { id: key, digest: lifetime.digest === bodyHash ? '' : lifetime.digest }; return;
      }
      if (lifetime?.expires <= Date.now()) { expired = true; return; }
      if (existing) return;
      const peer = this.peer(role);
      if (packet.kind !== 'control' && peer) {
        if (!this.spendBudget(role, packet.kind, false, !lifetime)) { budget = true; return; }
        if (!lifetime) this.sql.exec('INSERT INTO packet_lifetimes(id,digest,kind,expires) VALUES(?,?,?,?)', lifetimeId, bodyHash, packet.kind, Date.now() + TTL);
        fresh = !lifetime;
        send(peer, { type: 'message', id: key, delivery_id: crypto.randomUUID(), wire: packet.wire, digest: bodyHash, buffered: false });
        forwarded = true;
        return;
      }
      const count = this.sql.exec(`SELECT COUNT(*) AS n FROM ${inbox}`).one().n;
      if (count >= (packet.kind === 'data' ? MAX_QUEUE - 32 : MAX_QUEUE)) { full = true; return; }
      if (!this.spendBudget(role, packet.kind, packet.kind === 'data', !lifetime)) { budget = true; return; }
      if (!lifetime) {
        lifetime = { expires: Date.now() + TTL };
        this.sql.exec('INSERT INTO packet_lifetimes(id,digest,kind,expires) VALUES(?,?,?,?)', lifetimeId, bodyHash, packet.kind, lifetime.expires);
        fresh = true;
      }
      this.sql.exec(`INSERT INTO ${inbox}(id,wire,digest,kind,expires) VALUES(?,?,?,?,?)`, key, packet.wire, bodyHash, packet.kind, lifetime.expires);
    });
    if (existing && (!sameHash(existing.digest, bodyHash) || existing.id !== key)) {
      send(socket, { type: 'error', id: packet.id, code: 'id_conflict', retry_after_ms: 60_000 }); return;
    }
    if (full) { send(socket, { type: 'error', id: packet.id, code: 'queue_full', retry_after_ms: 30_000 }); return; }
    // The same answer as a full mailbox. The app keeps a refused data record on the phone and sends on; any other class keeps its
    // record and reconnects after 30 s. A reply arriving after the app's 15 s publish timeout reaches its fail() path, which honours the delay.
    if (budget) { send(socket, { type: 'error', id: packet.id, code: 'queue_full', retry_after_ms: 30_000 }); return; }
    if (expired) { send(socket, { type: 'error', id: packet.id, code: 'expired', retry_after_ms: 0 }); return; }
    if (!forwarded) {
      await this.ensureAlarm();
      if (!this.active(socket)) return fresh;
      const peer = this.peer(role); if (peer) this.pump(peer);
    }
    send(socket, { type: 'accepted', id: packet.id, mode: forwarded ? 'forwarded' : 'buffered' });
    return fresh;
  }

  // Counts, per UTC day inside the caller's transaction, the room's buffered data inserts and the sender's new packet ids;
  // returns false, spending nothing, once either is spent.
  spendBudget(role, kind, data, fresh) {
    if (!data && !fresh) return true;
    const day = Math.floor(Date.now() / DAY);
    const row = this.sql.exec("SELECT value FROM metadata WHERE key='budget'").toArray()[0];
    let spent = row ? JSON.parse(row.value) : null;
    if (!spent || spent.day !== day) spent = { day, data: 0 };
    // A row without per-role counts (none, or one shared number) starts both roles at zero.
    if (typeof spent.fresh !== 'object' || spent.fresh === null) spent.fresh = {};
    const used = spent.fresh[role] ?? 0;
    if (data && spent.data >= DAILY_DATA_BUDGET) return false;
    const trial = this.metadata()?.trial;
    const limit = trial && !trial.joined ? UNJOINED_NEW_IDS : kind === 'data' ? DAILY_NEW_DATA_IDS : DAILY_NEW_IDS;
    if (fresh && used >= limit) return false;
    if (data) spent.data++;
    if (fresh) spent.fresh[role] = used + 1;
    this.sql.exec("INSERT OR REPLACE INTO metadata(key,value) VALUES('budget',?)", JSON.stringify(spent));
    return true;
  }

  consume(socket, packet) {
    const state = socket.deserializeAttachment();
    if (Object.keys(packet).length !== 3 || typeof packet.id !== 'string' || !new RegExp(`^${prefix(state.role)}[0-3][a-f0-9]{64}$`).test(packet.id) ||
        typeof packet.digest !== 'string' || !/^[a-f0-9]{64}$/.test(packet.digest)) throw new Error('invalid_consumption');
    const inbox = table(state.role);
    const stored = this.sql.exec(`SELECT digest FROM ${inbox} WHERE id=?`, packet.id).toArray()[0];
    if (stored && !sameHash(stored.digest, packet.digest)) throw new Error('invalid_consumption');
    if (stored) this.sql.exec(`DELETE FROM ${inbox} WHERE id=?`, packet.id);
    state.inFlight = state.inFlight.filter(id => id !== packet.id);
    socket.serializeAttachment(state);
    send(socket, { type: 'consumed', id: packet.id });
    this.pump(socket);
  }

  pump(socket) {
    if (socket.readyState !== 1) return;
    const state = socket.deserializeAttachment();
    const slots = WINDOW - state.inFlight.length;
    if (slots <= 0) return;
    const exclusions = state.inFlight.length ? `AND id NOT IN (${state.inFlight.map(() => '?').join(',')})` : '';
    const rows = this.sql.exec(`SELECT id,wire,digest FROM ${table(state.role)} WHERE expires>? ${exclusions} ORDER BY substr(id,2,1),expires,id LIMIT ?`, Date.now(), ...state.inFlight, slots).toArray();
    for (const row of rows) {
      send(socket, { type: 'message', ...row, delivery_id: crypto.randomUUID(), buffered: true });
      state.inFlight.push(row.id);
    }
    socket.serializeAttachment(state);
  }

  cleanupExpired() {
    if (!this.hasSchema()) return;
    this.cleanupRegistration();
    this.ctx.storage.transactionSync(() => {
      // Backfill existing queues with their own deadline; never renew on first reconnect.
      for (const inbox of ['parent_inbox','child_inbox']) {
        // A packet stored before lifetimes existed keeps the deadline it was given.
        this.sql.exec(`INSERT OR IGNORE INTO packet_lifetimes(id,digest,kind,expires) SELECT substr(id,1,1)||substr(id,3),digest,kind,expires FROM ${inbox}`);
      }
      for (const inbox of ['parent_inbox','child_inbox']) this.sql.exec(`DELETE FROM ${inbox} WHERE expires<=?`, Date.now());
    });
  }

  async ensureAlarm() {
    if (!this.hasSchema()) return;
    const current = await this.ctx.storage.getAlarm();
    const nextPacket = this.sql.exec('SELECT MIN(expires) AS expiry FROM (SELECT MIN(expires) AS expires FROM parent_inbox UNION ALL SELECT MIN(expires) FROM child_inbox)').one().expiry;
    const oldestLine = this.sql.exec('SELECT MIN(expires) AS expiry FROM packet_lifetimes').one().expiry;
    const nextLines = oldestLine === null ? Infinity : Math.max(oldestLine + LIFETIME_GRACE, Date.now() + HOUR);
    const owner = this.metadata();
    const next = Math.min(nextPacket ?? Infinity, nextLines, owner ? owner.last_active + REGISTRATION_TTL : Infinity, this.trialEnd() ?? Infinity);
    if (Number.isFinite(next) && (current === null || current > next || current <= Date.now())) await this.ctx.storage.setAlarm(Math.max(Date.now() + 1000, next));
  }

  async alarm() {
    await this.dropIdleTrial();
    this.cleanupExpired();
    if (this.hasSchema()) this.sql.exec('DELETE FROM packet_lifetimes WHERE id IN (SELECT id FROM packet_lifetimes WHERE expires<=? ORDER BY expires LIMIT ?)', Date.now() - LIFETIME_GRACE, LINES_PER_WAKE);
    await this.ensureAlarm();
  }

  webSocketClose(socket, code) {
    const state = socket.deserializeAttachment();
    try { socket.close(code === 1006 ? 1001 : code, 'Disconnected'); } catch { /* Already closed. */ }
    if (state) {
      try { this.keepFrameCount(state); } catch { /* The count starts again; nothing else is lost. */ }
      const peer = this.peer(state.role);
      if (peer && !this.ctx.getWebSockets(state.role).some(s => s !== socket && s.readyState === 1)) send(peer, { type: 'peer', online: false });
    }
  }

  webSocketError(socket) { this.webSocketClose(socket, 1011); }
}
