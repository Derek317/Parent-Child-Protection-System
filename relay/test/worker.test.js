import { test } from 'node:test';
import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import { DatabaseSync } from 'node:sqlite';
import { family, header, headerV2, removal, childIdentity, sha, wire } from './proofs.js';

registerHooks({ resolve: (specifier, context, next) => specifier === 'cloudflare:workers'
  ? { url: 'data:text/javascript,export class DurableObject {}', shortCircuit: true } : next(specifier, context) });
globalThis.WebSocketRequestResponsePair = class {};
const { default: worker, FamilyRoom } = await import('../src/worker.js');

async function route(authorization, { room, method = 'GET' } = {}) {
  let reached = 0;
  const env = { FAMILIES: { idFromName: name => name, get: () => ({ fetch: async () => { reached++; return new Response(null, { status: 204 }); } }) } };
  const headers = new Headers({ Authorization: authorization });
  if (method === 'GET') headers.set('Upgrade', 'websocket');
  const response = await worker.fetch({ method, url: `https://relay.example/v1/rooms/${room}`, headers }, env);
  return { status: response.status, code: response.status === 204 ? null : (await response.json()).error.code, reached };
}
const forge = (authorization, change) => 'IGGuard ' + Buffer.from(JSON.stringify({
  ...JSON.parse(Buffer.from(authorization.slice(8), 'base64url')), ...change })).toString('base64url');

test('audit M5: a proof that does not verify never reaches a Durable Object', async () => {
  const f = family(), other = family('01234567-89ab-cdef-0123-456789abcdef'), child = childIdentity();
  const otherSignature = JSON.parse(Buffer.from(header(other).slice(8), 'base64url')).signature;
  for (const [name, authorization, room = f.room, method] of [
    ['parent, bad signature', forge(header(f), { signature: otherSignature })],
    ['parent v2, bad signature', forge(headerV2(f, 'parent', child), { signature: otherSignature })],
    ['parent, signed for another room', header(other)],
    ['parent, room id not its key', forge(header(f), { room: other.room }), other.room],
    ['parent, stale', forge(header(f), { ts_ms: Date.now() - 121_000 })],
    ['child v2, signed by another key', headerV2(f, 'child', child, { signer: childIdentity() })],
    ['child v2, another room', headerV2(other, 'child', child)],
    ['child v1, another room', header(other, 'child')],
    ['child DELETE', header(f, 'child'), f.room, 'DELETE'],
  ]) {
    const result = await route(authorization, { room, method });
    assert.equal(result.status, 401, name);
    assert.equal(result.reached, 0, name);
  }
});

test('a genuine proof reaches its room; a genuine one outside the time window is answered stale_time', async () => {
  const f = family(), child = childIdentity();
  for (const authorization of [header(f), headerV2(f, 'parent', child), headerV2(f, 'child', child), header(f, 'child')]) {
    assert.equal((await route(authorization, { room: f.room })).reached, 1);
  }
  assert.equal((await route(removal(f), { room: f.room, method: 'DELETE' })).reached, 1);
  // A login proof never deletes, a deletion proof never connects.
  for (const authorization of [header(f), headerV2(f, 'parent', child)]) assert.deepEqual(await route(authorization, { room: f.room, method: 'DELETE' }), { status: 401, code: 'unauthorized', reached: 0 });
  assert.deepEqual(await route(removal(f), { room: f.room }), { status: 401, code: 'unauthorized', reached: 0 });
  for (const authorization of [headerV2(f, 'parent', child, { ts: Date.now() - 121_000 }), headerV2(f, 'child', child, { ts: Date.now() + 121_000 })]) {
    assert.deepEqual(await route(authorization, { room: f.room }), { status: 401, code: 'stale_time', reached: 0 });
  }
});

function familyRoom() {
  const db = new DatabaseSync(':memory:'), sockets = [], alarm = {};
  const sql = { exec: (query, ...args) => {
    const rows = /^\s*SELECT/i.test(query) ? db.prepare(query).all(...args) : (db.prepare(query).run(...args), []);
    return { toArray: () => rows, one: () => rows[0] };
  } };
  const ctx = { storage: { sql, transactionSync: fn => fn(), getAlarm: async () => null, setAlarm: async at => { alarm.at = at; },
    deleteAll: async () => { for (const { name } of db.prepare("SELECT name FROM sqlite_master WHERE type='table'").all()) db.exec(`DROP TABLE ${name}`); } },
    setWebSocketAutoResponse() {}, getWebSockets: role => sockets.filter(s => !role || s.attachment.role === role) };
  const room = new FamilyRoom(ctx, {});
  room.ensureSchema();
  sql.exec("INSERT INTO metadata(key,value) VALUES('owner',?)", JSON.stringify({ epoch: 'e', last_active: Date.now() }));
  const socket = role => ({ readyState: 1, sent: [], attachment: { role, epoch: 'e', inFlight: [], rateAt: 0, rateCount: 0 },
    deserializeAttachment() { return this.attachment; }, serializeAttachment(a) { this.attachment = a; }, send(text) { this.sent.push(JSON.parse(text)); } });
  return { room, sql, alarm, sockets, socket, connect: s => { sockets.push(s); room.pump(s); } };
}

test('a pairing record queued before 9 parent controls is in the first window of the child, whatever the ids hash to', async () => {
  const realNow = Date.now;
  let clock = realNow();
  Date.now = () => ++clock;
  try {
    const { room, socket, connect } = familyRoom(), parent = socket('parent');
    const m3 = ['control:m3a:0', 'control:m3b:0', 'control:m3c:0'].sort((a, b) => sha(b).localeCompare(sha(a)))[0];
    const controls = [];
    for (let n = 0; controls.length < 9; n++) if (sha(`control:c${n}:0`) < sha(m3)) controls.push(`control:c${n}:0`);
    const ids = [m3, ...controls];
    await room.publish(parent, { type: 'publish', id: 'alert:a:0', kind: 'urgent', wire: wire('alert') });
    for (const id of ids) await room.publish(parent, { type: 'publish', id, kind: 'control', wire: wire(id) });
    assert.ok(parent.sent.every(m => m.type === 'accepted' && m.mode === 'buffered'));
    const child = socket('child');
    connect(child);
    assert.deepEqual(child.sent.map(m => m.id), ids.slice(0, 8).map(id => 'c0' + sha(id)));
  } finally { Date.now = realNow; }
});

test('the clean-up timer removes an idle new room without a trace, but never one with a phone connected or from before the trial', async () => {
  const DAY = 86_400_000, idle = days => Date.now() - days * DAY - 1000;
  const set = (r, owner) => r.sql.exec("UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify({ epoch: 'e', ...owner }));
  const owner = r => JSON.parse(r.sql.exec("SELECT value FROM metadata WHERE key='owner'").one().value);
  for (const [name, days, trial, gone] of [
    ['no child, 2 days', 2, { since: idle(2), joined: false }, true], ['no child, 1 day', 1, { since: idle(1), joined: false }, false],
    ['child joined, 13 days', 13, { since: idle(13), joined: true }, false], ['child joined, 14 days', 14, { since: idle(14), joined: true }, true],
    ['registered before the trial existed, 60 days', 60, undefined, false],
  ]) {
    const r = familyRoom(); set(r, { last_active: idle(days), trial });
    await r.room.alarm();
    assert.equal(r.room.hasSchema(), !gone, name);
    if (!gone) assert.ok(r.alarm.at > Date.now() && r.alarm.at <= Date.now() + 90 * DAY, name);
  }
  const connected = familyRoom(); set(connected, { last_active: idle(3), trial: { since: idle(3), joined: false } });
  connected.connect(connected.socket('parent'));
  await connected.room.alarm();
  assert.ok(owner(connected).last_active > Date.now() - 5000);
  assert.ok(connected.alarm.at > Date.now() + 1.9 * DAY);
});

test('id lines stay 3 days past their deadline, then go at most 500 per wake, oldest first, an hour apart', async () => {
  const DAY = 86_400_000, HOUR = 3_600_000, r = familyRoom(), now = Date.now();
  const add = (id, expires) => r.sql.exec("INSERT INTO packet_lifetimes(id,digest,kind,expires) VALUES(?,'d','data',?)", id, expires);
  const left = () => r.sql.exec('SELECT id FROM packet_lifetimes ORDER BY expires').toArray().map(l => l.id);
  add('in-grace', now - 3 * DAY + 2 * HOUR);
  await r.room.alarm(); assert.deepEqual(left(), ['in-grace']);
  assert.ok(Math.abs(r.alarm.at - now - 2 * HOUR) < 5000, 'the next wake is when it is due');
  for (let n = 0; n < 1_100; n++) add(`old:${n}`, now - 30 * DAY + n);
  r.room.cleanupExpired(); assert.equal(left().length, 1_101, 'a login removes none');
  for (const [rest, first] of [[601, 'old:500'], [101, 'old:1000'], [1, 'in-grace']]) {
    await r.room.alarm();
    assert.equal(left().length, rest); assert.equal(left()[0], first);
    assert.ok(r.alarm.at >= Date.now() + HOUR - 1000, 'at least an hour later');
  }
});
