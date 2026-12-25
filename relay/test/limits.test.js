import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { setTimeout as delay } from 'node:timers/promises';
import { family, header, headerV2, childIdentity, runtime, connection, publish, consume, remove, wire, sql } from './helpers.js';

const DAY = 86_400_000, HOUR = 3_600_000;
const row = async (mf, f, key) => { const r = (await sql(mf, f.room, 'SELECT value FROM metadata WHERE key=?', key))[0]; return r && JSON.parse(r.value); };
const put = (mf, f, key, value) => sql(mf, f.room, 'INSERT OR REPLACE INTO metadata(key,value) VALUES(?,?)', key, JSON.stringify(value));
const tables = async (mf, f) => (await sql(mf, f.room, "SELECT name FROM sqlite_master WHERE type='table'")).map(r => r.name).filter(n => !/^(__miniflare|_cf_)/.test(n));
const until = async check => { for (let n = 0; n < 100; n++) { const value = await check(); if (value) return value; await delay(50); } assert.fail('timed out'); };
const join = async (mf, f, role = 'parent', authorization) => { const c = await connection(mf, f, role, authorization); assert.equal(c.response.status, 101); await c.next(m => m.type === 'ready'); return c; };

test('a phone with a full 512-record mailbox, its repeats and its replays stays far below the frame limits', { timeout: 120_000 }, async () => {
  const mf = runtime();
  try {
    const f = family(); (await join(mf, f)).close();
    const child = await join(mf, f, 'child');
    const ids = Array.from({ length: 512 }, (_, n) => n < 480 ? [`backlog:${n}`, 'data'] : [`alert:${n}`, 'urgent']);
    // The app leaves 100 ms between frames; 25 ms here is four times as fast.
    const pass = async () => { for (const [id, kind] of ids) { assert.equal((await publish(child, id, wire(id), kind)).mode, 'buffered', id); await delay(25); } };
    await pass();                                                       // new records: not counted
    await pass();                                                       // the same records again, as after a missing receipt
    for (let n = 0; n < 20; n++) { child.send({ type: 'replay' }); await child.next(m => m.type === 'replay_complete'); }
    child.close();
    const counted = (await until(() => row(mf, f, 'frames'))).child.count;
    assert.equal(counted, 512 + 20);
    // The parent takes all 512: consuming what it was sent is never counted.
    const parent = await join(mf, f), seen = new Set();
    for (let n = 0; n < 512; n++) { const m = await parent.next(x => x.type === 'message'); seen.add(m.id); consume(parent, m); }
    assert.equal(seen.size, 512);
    parent.send({ type: 'replay' }); await parent.next(m => m.type === 'replay_complete');
    parent.close(); await delay(200);
    assert.equal((await row(mf, f, 'frames')).parent.count, 1);              // the replay only
  } finally { await mf.dispose(); }
});

test('a connection that sends hundreds of frames a second is closed; the next login works', async () => {
  const mf = runtime();
  try {
    for (const frame of ['{', '{"type":"replay"}', JSON.stringify({ type: 'consume', id: 'p0' + 'a'.repeat(64), digest: 'a'.repeat(64) }), JSON.stringify({ type: 'publish', id: 'x', kind: 'data', wire: wire('x') })]) {
      const f = family(randomUUID()), parent = await join(mf, f);
      for (let n = 0; n < 700; n++) parent.socket.send(frame);
      await until(async () => (await row(mf, f, 'frames') ?? { parent: 1 }) && !parent.messages.length || parent.messages.length > 100);
      await delay(300);
      const answered = parent.messages.length;
      assert.ok(answered <= 400, `${frame.slice(0, 20)}: ${answered} of 700 frames were answered`);
      const again = await join(mf, f); assert.equal((await publish(again, 'after', wire('after'), 'control')).mode, 'buffered'); again.close();
    }
  } finally { await mf.dispose(); }
});

test('the hourly limit covers a role across reconnects, says when to come back, and leaves the other phone alone', async () => {
  const mf = runtime();
  try {
    const f = family(), parent = await join(mf, f), at = Date.now() - HOUR / 2;
    await put(mf, f, 'frames', { child: { at, count: 39_990 } });
    let child = await join(mf, f, 'child');
    assert.equal((await publish(child, 'new-1')).mode, 'forwarded');       // new records do not count
    for (let n = 0; n < 10; n++) { child.send({ type: 'replay' }); await child.next(m => m.type === 'replay_complete'); }
    child.send({ type: 'replay' });
    assert.equal((await until(async () => { const c = (await row(mf, f, 'frames')).child; return c.count > 40_000 && c; })).at, at);
    const refused = (await connection(mf, f, 'child')).response;
    assert.equal(refused.status, 429);
    const wait = Number(refused.headers.get('Retry-After')); assert.ok(wait > 1700 && wait <= 1800, String(wait));
    assert.equal((await publish(parent, 'cmd', wire('cmd'), 'control')).mode, 'buffered');
    const other = await join(mf, f); other.close();
    await put(mf, f, 'frames', { child: { at: Date.now() - HOUR, count: 40_001 } });
    child = await join(mf, f, 'child'); assert.equal((await child.next(m => m.type === 'message')).wire, wire('cmd'));
    child.close(); parent.close();
  } finally { await mf.dispose(); }
});

test('a phone that repeats more than 1 000 forwarded, unconfirmed records for an hour is never shut out', { timeout: 120_000 }, async () => {
  const mf = runtime();
  try {
    const f = family(), parent = await join(mf, f), child = await join(mf, f, 'child'), ids = Array.from({ length: 1_100 }, (_, n) => `chat:${n}`);
    const pass = async () => { for (const id of ids) { assert.equal((await publish(child, id)).mode, 'forwarded', id); await delay(18); } };
    await pass(); await pass(); child.close();
    const { at, count } = (await until(() => row(mf, f, 'frames'))).child; assert.equal(count, 1_100);
    // Ten frames a second for the whole hour, the most the app sends.
    await put(mf, f, 'frames', { child: { at, count: 35_999 } });
    const again = await join(mf, f, 'child'); assert.equal((await publish(again, 'chat:0')).mode, 'forwarded');
    assert.equal((await publish(again, 'alert:1', wire('alert:1'), 'urgent')).mode, 'forwarded');
    again.close(); parent.close();
  } finally { await mf.dispose(); }
});

test('a login that replaces a connection still open takes over its count', async () => {
  const mf = runtime();
  try {
    const f = family(); (await join(mf, f)).close();
    const first = await join(mf, f, 'child');
    for (let n = 0; n < 7; n++) { first.send({ type: 'replay' }); await first.next(m => m.type === 'replay_complete'); }
    assert.equal((await row(mf, f, 'frames'))?.child, undefined);          // still only with the open connection
    const second = await join(mf, f, 'child');
    second.send({ type: 'replay' }); await second.next(m => m.type === 'replay_complete'); second.close();
    await until(async () => (await row(mf, f, 'frames'))?.child?.count === 8);
  } finally { await mf.dispose(); }
});

test('a login that writes is limited per role; a proof works once', async () => {
  const mf = runtime();
  try {
    const f = family(), key = childIdentity();
    (await join(mf, f, 'parent', headerV2(f, 'parent', key))).close();
    (await join(mf, f, 'child', headerV2(f, 'child', key))).close();
    const owner = await row(mf, f, 'owner');
    assert.ok(owner.nonces[0][1] >= Date.now() + 9 * 60_000);
    owner.nonces = Array.from({ length: 128 }, () => [randomUUID(), Date.now() + 60_000]);
    await put(mf, f, 'owner', owner);
    const refused = (await connection(mf, f)).response;
    assert.equal(refused.status, 429); assert.equal(refused.headers.get('Retry-After'), '60');
    (await join(mf, f, 'child', headerV2(f, 'child', key))).close();       // the child has its own count
  } finally { await mf.dispose(); }
});

test('before a child joins, a room takes 200 new records a day; afterwards the family limits apply', async () => {
  const mf = runtime();
  try {
    const f = family(), parent = await join(mf, f), day = Math.floor(Date.now() / DAY);
    await put(mf, f, 'budget', { day, data: 0, fresh: { parent: 199 } });
    assert.equal((await publish(parent, 'm:1', wire('m:1'), 'control')).mode, 'buffered');
    assert.equal((await publish(parent, 'm:2', wire('m:2'), 'control')).code, 'queue_full');
    (await join(mf, f, 'child')).close();
    assert.equal((await publish(parent, 'm:2', wire('m:2'), 'control')).mode, 'buffered');
    parent.close();
  } finally { await mf.dispose(); }
});

test('an idle new room is removed completely, waiting commands keep it, and its own parent phone opens it again', async () => {
  const mf = runtime();
  try {
    const age = async (f, days) => { const o = await row(mf, f, 'owner'); await put(mf, f, 'owner', { ...o, last_active: Date.now() - days * DAY - 1, trial: { ...o.trial, since: Date.now() - days * DAY - 1 } }); };
    const empty = family(randomUUID()); (await join(mf, empty)).close(); await delay(50); await age(empty, 2);
    assert.equal((await connection(mf, empty, 'child')).response.status, 409);
    assert.deepEqual(await tables(mf, empty), []);
    const back = await join(mf, empty), child = await join(mf, empty, 'child');
    assert.equal((await publish(child, 'hello')).mode, 'forwarded'); back.close(); child.close();

    const waiting = family(randomUUID()), p = await join(mf, waiting);
    assert.equal((await publish(p, 'cmd', wire('cmd'), 'control')).mode, 'buffered'); p.close(); await delay(50); await age(waiting, 5);
    const late = await join(mf, waiting, 'child'); assert.equal((await late.next(m => m.type === 'message')).wire, wire('cmd'));
    assert.equal((await row(mf, waiting, 'owner')).trial.joined, true); late.close(); await delay(50);
    // Joined and in use for more than a day: the ordinary 90-day rule from now on.
    await age(waiting, 1); (await join(mf, waiting)).close();
    assert.equal((await row(mf, waiting, 'owner')).trial, undefined);
  } finally { await mf.dispose(); }
});

test('the marker of a room no child joined goes after 14 days; that of a joined room stays, so its child is still told', async () => {
  const mf = runtime();
  try {
    const young = family(randomUUID()); (await join(mf, young)).close(); assert.equal((await remove(mf, young)).status, 204);
    assert.equal((await connection(mf, young)).response.status, 410);
    const until = Number((await sql(mf, young.room, "SELECT value FROM metadata WHERE key='retired'"))[0].value.slice(6));
    assert.ok(Math.abs(until - Date.now() - 14 * DAY) < 60_000);
    await sql(mf, young.room, "UPDATE metadata SET value=? WHERE key='retired'", `trial:${Date.now() - 1}`);
    assert.equal((await connection(mf, young, 'child')).response.status, 409);
    assert.deepEqual(await tables(mf, young), []);
    const settled = family(randomUUID()); (await join(mf, settled)).close(); await delay(50);
    (await join(mf, settled, 'child')).close(); await delay(50); assert.equal((await row(mf, settled, 'owner')).trial.joined, true);
    assert.equal((await remove(mf, settled)).status, 204);
    assert.equal((await sql(mf, settled.room, "SELECT value FROM metadata WHERE key='retired'"))[0].value, '1');
    assert.equal((await connection(mf, settled, 'child')).response.status, 410);
  } finally { await mf.dispose(); }
});

test('a child phone that only fetches parent commands, and sends nothing, gets each one once', async () => {
  const mf = runtime();
  try {
    const f = family(), key = childIdentity(), parent = await join(mf, f, 'parent', headerV2(f, 'parent', key));
    for (let n = 0; n < 5; n++) {
      assert.equal((await publish(parent, `command:${n}`, wire(`command:${n}`), 'control')).mode, 'buffered');
      const child = await join(mf, f, 'child', headerV2(f, 'child', key));
      const command = await child.next(m => m.type === 'message'); assert.equal(command.wire, wire(`command:${n}`));
      consume(child, command); await child.next(m => m.type === 'consumed'); child.close();
      await parent.next(m => m.type === 'peer' && !m.online);
    }
    assert.equal((await sql(mf, f.room, 'SELECT COUNT(*) AS n FROM child_inbox'))[0].n, 0);
    parent.close();
  } finally { await mf.dispose(); }
});
