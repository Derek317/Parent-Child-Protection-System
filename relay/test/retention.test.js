import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { family, header, headerV2, removal, childIdentity, runtime, connection, publish, consume, remove, sql } from './helpers.js';

const day = 86_400_000;
// A family in normal use: its room has outlived the trial of a new one.
const settle = async (mf, f) => { const { trial, ...rest } = await owner(mf, f); await sql(mf, f.room, "UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify(rest)); };
const owner = async (mf, f) => JSON.parse((await sql(mf, f.room, "SELECT value FROM metadata WHERE key='owner'"))[0].value);

test('HTTP retirement requires a fresh signed parent proof and purges before acknowledgment', async () => {
  const mf = runtime();
  try {
    const f = family(), auth = header(f), p = await connection(mf, f, 'parent', auth); p.close();
    const c = await connection(mf, f, 'child'); await publish(c, 'pending');
    assert.equal((await remove(mf, f, header(f, 'child'))).status, 401);
    assert.equal((await remove(mf, f, auth)).status, 401);
    // Not even a login proof the relay has never seen.
    assert.equal((await remove(mf, f, header(f))).status, 401);
    assert.equal((await remove(mf, f, headerV2(f, 'parent', childIdentity()))).status, 401);
    assert.equal((await connection(mf, f, 'parent', removal(f))).response.status, 401);
    assert.equal((await remove(mf, f, removal({ ...f, capability_hash: 'a'.repeat(64) }))).status, 401);
    assert.equal((await sql(mf, f.room, 'SELECT COUNT(*) AS n FROM parent_inbox'))[0].n, 1);
    assert.equal((await remove(mf, f)).status, 204);
    assert.equal((await sql(mf, f.room, 'SELECT COUNT(*) AS n FROM parent_inbox'))[0].n, 0);
    assert.equal((await connection(mf, f, 'child')).response.status, 410);
  } finally { await mf.dispose(); }
});

test('valid parent retirement also revokes an empty room before its first registration', async () => {
  const mf = runtime();
  try {
    const f = family();
    assert.equal((await remove(mf, f)).status, 204);
    assert.equal((await connection(mf, f, 'child')).response.status, 410);
  } finally { await mf.dispose(); }
});

test('relay ciphertext has a seven-day nonrenewing deadline', async () => {
  const mf = runtime();
  try {
    const f = family(), p = await connection(mf, f); p.close();
    const c = await connection(mf, f, 'child'), now = Date.now();
    await publish(c, 'ttl:0');
    const first = (await sql(mf, f.room, 'SELECT expires FROM parent_inbox'))[0].expires;
    assert.ok(first >= now + 7 * day && first <= Date.now() + 7 * day);
    await publish(c, 'ttl:0');
    assert.equal((await sql(mf, f.room, 'SELECT expires FROM parent_inbox'))[0].expires, first);
    c.close();
  } finally { await mf.dispose(); }
});

test('only authenticated parent can retire; purge closes peers and prevents old capability reuse', async () => {
  const mf = runtime();
  try {
    const f = family(), p = await connection(mf, f), c = await connection(mf, f, 'child');
    await publish(p, 'control', undefined, 'control');
    // No message on an open connection deletes a room, whoever sends it.
    for (const phone of [c, p]) { phone.send({ type: 'retire' }); assert.equal((await phone.next(m => m.type === 'error')).code, 'invalid_packet'); }
    assert.equal((await sql(mf, f.room, 'SELECT COUNT(*) AS n FROM child_inbox'))[0].n, 1);
    const closed = Promise.all([p, c].map(client => new Promise(resolve => client.socket.addEventListener('close', resolve, { once: true }))));
    assert.equal((await remove(mf, f)).status, 204); await closed;
    for (const table of ['parent_inbox', 'child_inbox']) assert.equal((await sql(mf, f.room, `SELECT COUNT(*) AS n FROM ${table}`))[0].n, 0);
    assert.equal((await sql(mf, f.room, "SELECT COUNT(*) AS n FROM metadata WHERE key='owner'"))[0].n, 0);
    assert.equal((await connection(mf, f, 'child')).response.status, 410);
    assert.equal((await connection(mf, f)).response.status, 410);
  } finally { await mf.dispose(); }
});

test('idle registration expiry purges data and retires the room for good', async () => {
  const mf = runtime();
  try {
    const f = family(), p = await connection(mf, f); p.close();
    const c = await connection(mf, f, 'child'); await publish(c, 'pending'); c.close(); await settle(mf, f);
    const metadata = await owner(mf, f);
    assert.ok(metadata.last_active >= Date.now() - 5000);
    metadata.last_active = Date.now() - 90 * day - 1;
    await sql(mf, f.room, "UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify(metadata));
    assert.equal((await connection(mf, f, 'child')).response.status, 410);
    assert.equal((await sql(mf, f.room, 'SELECT COUNT(*) AS n FROM parent_inbox'))[0].n, 0);
    assert.equal((await connection(mf, f)).response.status, 410);
    // No passage of time reopens a retired room: the old key and capability stay refused.
    await sql(mf, f.room, "UPDATE metadata SET value=? WHERE key IN ('revoked_until','retired')", String(Date.now() - 1));
    assert.equal((await connection(mf, f, 'child')).response.status, 410);
    assert.equal((await connection(mf, f)).response.status, 410);
    assert.deepEqual((await sql(mf, f.room, 'SELECT key FROM metadata')).map(r => r.key), ['retired']);
  } finally { await mf.dispose(); }
});

test('a parent DELETE answers 204 for a never-registered, an already-retired and an expired room', async () => {
  const mf = runtime();
  try {
    const fresh = family();
    assert.equal((await remove(mf, fresh)).status, 204);                       // never registered
    assert.equal((await remove(mf, fresh)).status, 204);                       // already retired
    const idle = family('01234567-89ab-cdef-0123-456789abcdef'), p = await connection(mf, idle); p.close(); await settle(mf, idle);
    const metadata = await owner(mf, idle);
    metadata.last_active = Date.now() - 90 * day - 1;
    await sql(mf, idle.room, "UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify(metadata));
    assert.equal((await remove(mf, idle)).status, 204);                        // registration expired
    assert.deepEqual((await sql(mf, idle.room, 'SELECT key FROM metadata')).map(r => r.key), ['retired']);
  } finally { await mf.dispose(); }
});

test('retirement survives restart and in-flight publish cannot recreate the room', async () => {
  const directory = await mkdtemp(join(tmpdir(), 'ig-retention-'));
  let mf = runtime(directory);
  try {
    const f = family(), p = await connection(mf, f), c = await connection(mf, f, 'child');
    for (let i = 0; i < 20; i++) c.send({ type: 'publish', id: `race:${i}`, wire: JSON.stringify({ e2ee: btoa('0'.repeat(40)) }), kind: 'data' });
    assert.equal((await remove(mf, f)).status, 204);
    await mf.dispose(); mf = runtime(directory);
    assert.equal((await connection(mf, f)).response.status, 410);
    assert.equal((await connection(mf, f, 'child')).response.status, 410);
    for (const table of ['parent_inbox', 'child_inbox', 'packet_lifetimes']) assert.equal((await sql(mf, f.room, `SELECT COUNT(*) AS n FROM ${table}`))[0].n, 0);
    assert.deepEqual((await sql(mf, f.room, 'SELECT key FROM metadata')).map(row => row.key), ['retired']);
  } finally { await mf.dispose(); await rm(directory, { recursive: true, force: true }); }
});

test('forwarded and consumed packets retain their original deadline on later resubmission', async () => {
  const mf = runtime();
  try {
    const f = family(), p = await connection(mf, f), c = await connection(mf, f, 'child');
    await publish(c, 'forwarded'); await p.next(m => m.type === 'message');
    await sql(mf, f.room, 'UPDATE packet_lifetimes SET expires=?', Date.now() - 1);
    assert.equal((await publish(c, 'forwarded')).code, 'expired');
    assert.equal((await sql(mf, f.room, 'SELECT COUNT(*) AS n FROM parent_inbox'))[0].n, 0);
    p.close(); c.close();
  } finally { await mf.dispose(); }
});

test('legacy registration gets an idle grace period while existing packets keep their own deadline', async () => {
  const mf = runtime();
  try {
    const f = family(), p = await connection(mf, f); p.close();
    const c = await connection(mf, f, 'child'); await publish(c, 'legacy'); c.close();
    const legacy = await owner(mf, f); delete legacy.last_active; delete legacy.trial;
    await sql(mf, f.room, "UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify(legacy));
    await sql(mf, f.room, 'DELETE FROM packet_lifetimes');
    const originalDeadline = Date.now() + 6 * day;
    await sql(mf, f.room, 'UPDATE parent_inbox SET expires=?', originalDeadline);
    const parent = await connection(mf, f); await parent.next(m => m.type === 'ready');
    assert.equal((await sql(mf, f.room, 'SELECT expires FROM parent_inbox'))[0].expires, originalDeadline);
    assert.ok((await owner(mf, f)).last_active >= Date.now() - 5000);
    parent.close();
    const again = await connection(mf, f);
    assert.equal((await sql(mf, f.room, 'SELECT expires FROM parent_inbox'))[0].expires, originalDeadline);
    again.close();
  } finally { await mf.dispose(); }
});

test('legacy lifetime backfill leaves packets untouched when lifetime storage fails', async () => {
  const mf = runtime();
  try {
    const f = family(), p = await connection(mf, f); p.close();
    const c = await connection(mf, f, 'child'); await publish(c, 'legacy-atomic'); c.close();
    await sql(mf, f.room, 'DELETE FROM packet_lifetimes');
    const original = Date.now() + 6 * day;
    await sql(mf, f.room, 'UPDATE parent_inbox SET expires=?', original);
    await sql(mf, f.room, "CREATE TRIGGER refuse_lifetime BEFORE INSERT ON packet_lifetimes BEGIN SELECT RAISE(FAIL,'test storage unavailable'); END");
    assert.equal((await connection(mf, f)).response.status, 503);
    assert.equal((await sql(mf, f.room, 'SELECT expires FROM parent_inbox'))[0].expires, original);
    await sql(mf, f.room, 'DROP TRIGGER refuse_lifetime');
    const parent = await connection(mf, f); await parent.next(m => m.type === 'ready');
    assert.equal((await sql(mf, f.room, 'SELECT expires FROM parent_inbox'))[0].expires, original);
    parent.close();
  } finally { await mf.dispose(); }
});

test('consumption never renews a packet deadline and repeated retirement changes nothing', async () => {
  const mf = runtime();
  try {
    const f = family(), p = await connection(mf, f), c = await connection(mf, f, 'child');
    await publish(p, 'consumed-control', undefined, 'control');
    const packet = await c.next(m => m.type === 'message'); consume(c, packet);
    await c.next(m => m.type === 'consumed');
    const original = (await sql(mf, f.room, 'SELECT expires FROM packet_lifetimes'))[0].expires;
    await publish(p, 'consumed-control', undefined, 'control');
    assert.equal((await sql(mf, f.room, 'SELECT expires FROM child_inbox'))[0].expires, original);
    await sql(mf, f.room, 'UPDATE child_inbox SET expires=1');
    await sql(mf, f.room, 'UPDATE packet_lifetimes SET expires=1');
    assert.equal((await publish(p, 'consumed-control', undefined, 'control')).code, 'expired');
    assert.equal((await remove(mf, f)).status, 204);
    const marker = await sql(mf, f.room, 'SELECT key,value FROM metadata');
    assert.deepEqual(marker.map(r => r.key), ['retired']);
    assert.equal((await remove(mf, f, header(f, 'child'))).status, 401);
    const forged = JSON.parse(Buffer.from(removal(f).slice(8), 'base64url'));
    forged.signature = 'a'.repeat(forged.signature.length);
    assert.equal((await remove(mf, f, 'IGGuard ' + Buffer.from(JSON.stringify(forged)).toString('base64url'))).status, 401);
    assert.equal((await remove(mf, f)).status, 204);
    assert.deepEqual(await sql(mf, f.room, 'SELECT key,value FROM metadata'), marker);
  } finally { await mf.dispose(); }
});

test('legacy owners without lifecycle metadata still authenticate child access and support parent retirement', async () => {
  const mf = runtime();
  try {
    const f = family(), p = await connection(mf, f); p.close();
    const legacy = await owner(mf, f); delete legacy.last_active; delete legacy.epoch; delete legacy.trial;
    await sql(mf, f.room, "UPDATE metadata SET value=? WHERE key='owner'", JSON.stringify(legacy));
    const badChild = { ...f, capability: 'a'.repeat(43) };
    assert.equal((await connection(mf, badChild, 'child')).response.status, 401);
    const c = await connection(mf, f, 'child'); assert.equal(c.response.status, 101);
    assert.ok((await owner(mf, f)).last_active >= Date.now() - 5000);
    assert.equal((await publish(c, 'legacy-owner')).type, 'accepted');
    const parent = await connection(mf, f); await parent.next(m => m.type === 'message');
    assert.equal((await remove(mf, f)).status, 204);
    assert.equal((await connection(mf, f, 'child')).response.status, 410);
  } finally { await mf.dispose(); }
});

test('a room created by the previous relay, without a lifetime table, keeps working after the upgrade', async () => {
  const directory = await mkdtemp(join(tmpdir(), 'ig-retention-'));
  let mf = runtime(directory);
  try {
    const f = family(), p = await connection(mf, f); p.close();
    await sql(mf, f.room, 'DROP TABLE packet_lifetimes');
    await mf.dispose(); mf = runtime(directory); // a deploy restarts the room with the new code
    const c = await connection(mf, f, 'child'); assert.equal(c.response.status, 101);
    assert.equal((await publish(c, 'pre-upgrade-room')).type, 'accepted');
    const parent = await connection(mf, f); assert.equal(parent.response.status, 101);
    await parent.next(m => m.type === 'message');
  } finally { await mf.dispose(); await rm(directory, { recursive: true, force: true }); }
});
