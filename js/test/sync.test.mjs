// Devices syncing through a real Go server (test/server), and a Go device (test/device) reading
// what a TypeScript device wrote and writing back.
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join as path } from 'node:path';
import { createInterface } from 'node:readline';
import {
  Client, MemoryLocal, Replica, create, join, newGUID, DataKey, HasKeyError, PassphraseError,
  RejectedError, BucketResetError, NoKeyError, NoCopyError, look, LibraryCollection,
} from '../dist/synckosh.js';

const repo = new URL('../..', import.meta.url).pathname;
const bin = mkdtempSync(path(tmpdir(), 'synckosh-js-'));
for (const cmd of ['server', 'device']) {
  execFileSync('go', ['build', '-o', path(bin, cmd), './js/test/' + cmd], { cwd: repo, stdio: 'inherit' });
}
const server = spawn(path(bin, 'server'), { stdio: ['ignore', 'pipe', 'inherit'] });
const url = await new Promise((resolve, reject) => {
  createInterface({ input: server.stdout }).once('line', resolve);
  server.once('exit', (code) => reject(new Error(`server exited ${code}`)));
});

let n = 0;
async function test(name, fn) {
  try {
    await fn();
    n++;
  } catch (e) {
    console.error(`sync: ${name}: ${e.stack}`);
    server.kill();
    rmSync(bin, { recursive: true, force: true });
    process.exit(1);
  }
}

const passphrase = 'correct horse battery staple';
let buckets = 0;
const bucket = () => `bucket${++buckets}-${Date.now()}`;
async function device(token, key, more = {}) {
  const client = new Client({ url, token });
  return Replica.open({ client, local: new MemoryLocal(), key, ...more });
}
const texts = async (r, collection) => (await r.items(collection)).map((it) => it.private?.text).sort();

await test('two devices create, join and see each other\'s items, sealed', async () => {
  const token = bucket();
  const keyA = await create(new Client({ url, token }), passphrase, 'Main passphrase');
  await assert.rejects(create(new Client({ url, token }), passphrase, 'again'), HasKeyError);
  await assert.rejects(join(new Client({ url, token }), 'wrong passphrase'), PassphraseError);
  const keyB = await join(new Client({ url, token }), passphrase);
  assert.equal(keyB.id, keyA.id);
  assert.deepEqual(keyB.bytes(), keyA.bytes());

  const a = await device(token, keyA), b = await device(token, keyB);
  const [milk] = await a.put(
    { guid: newGUID(), collection: 'todos', datatype: 'todo', public: { order: 'V' }, private: { text: 'milk' } },
    { guid: newGUID(), collection: 'todos', datatype: 'todo', private: { text: 'eggs' } },
  );
  assert.deepEqual(await a.sync(), new Set([LibraryCollection])); // its own items change nothing it shows
  assert.deepEqual(await b.sync(), new Set([LibraryCollection, 'todos']));
  assert.deepEqual(await texts(b, 'todos'), ['eggs', 'milk']);
  assert.deepEqual(await b.sync(), new Set());
  assert.deepEqual((await b.get('todos', milk.guid)).public, { order: 'V' });

  await b.put({ ...(await b.get('todos', milk.guid)), private: { text: 'oat milk' } });
  const eggs = (await b.items('todos')).find((it) => it.private.text === 'eggs');
  await b.delete('todos', eggs.guid);
  await b.sync();
  assert.deepEqual(await a.sync(), new Set(['todos']));
  assert.deepEqual(await texts(a, 'todos'), ['oat milk']);
  assert.equal(await a.get('todos', eggs.guid), undefined); // removed once the server holds the delete

  // The server holds only sealed private parts.
  const raw = await new Client({ url, token }).pull({}, 0);
  assert.ok(raw.items.length >= 3);
  for (const it of raw.items) assert.deepEqual(Object.keys(it.private).sort().filter((k) => k !== 'public'), ['box', 'key']);
  const wire = JSON.stringify(raw);
  assert.ok(!wire.includes('milk') && !wire.includes('eggs'));
  // A pull can ask for some collections and datatypes only.
  const keys = await new Client({ url, token }).pull({ collections: [LibraryCollection], datatypes: ['sealedkey'] }, 0);
  assert.ok(keys.items.length >= 1 && keys.items.every((it) => it.collection === LibraryCollection && it.datatype === 'sealedkey'));
  const todos = await new Client({ url, token }).pull({ collections: ['todos', 'notes'], datatypes: ['todo'] }, 0);
  assert.ok(todos.items.length >= 2 && todos.items.every((it) => it.collection === 'todos'));
});

await test('a backup code joins a device, and its copy can be removed alone', async () => {
  const token = bucket();
  const key = await create(new Client({ url, token }), passphrase, 'Main');
  const a = await device(token, key);
  const { code, copy } = await key.backupCode('Backup code');
  const [stored] = await a.put(copy);
  await a.sync();
  assert.equal((await join(new Client({ url, token }), code)).id, key.id);
  await a.delete(LibraryCollection, stored.guid);
  await a.sync();
  await assert.rejects(join(new Client({ url, token }), code), PassphraseError);
  assert.equal((await join(new Client({ url, token }), passphrase)).id, key.id);
});

await test('mergers join offline edits; without one the newest wins', async () => {
  const token = bucket();
  const key = await create(new Client({ url, token }), passphrase, 'Main');
  const union = (l, r) => ({ deleted: false, private: { tags: [...new Set([...l.private.tags, ...r.private.tags])].sort() } });
  const a = await device(token, key, { mergers: { tagset: union } });
  const b = await device(token, key, { mergers: { tagset: union } });
  const [set] = await a.put({ guid: newGUID(), collection: 'notes', datatype: 'tagset', private: { tags: ['x'] } });
  const [note] = await a.put({ guid: newGUID(), collection: 'notes', datatype: 'note', private: { text: 'one' } });
  await a.sync();
  await b.sync();
  await a.put({ ...set, private: { tags: ['x', 'a'] } }, { ...note, private: { text: 'from a' } });
  await b.put({ ...(await b.get('notes', set.guid)), private: { tags: ['x', 'b'] } });
  await b.put({ ...(await b.get('notes', note.guid)), private: { text: 'from b' } });
  await a.sync();
  await b.sync();
  await a.sync();
  for (const r of [a, b]) {
    assert.deepEqual((await r.get('notes', set.guid)).private.tags, ['a', 'b', 'x']);
    assert.equal((await r.get('notes', note.guid)).private.text, 'from b');
  }
});

await test('a delete-before reaches every device, and pushes fill to the limits', async () => {
  const token = bucket();
  const key = await create(new Client({ url, token }), passphrase, 'Main');
  const a = await device(token, key, { limits: { pushItems: 2 } }), b = await device(token, key);
  for (let i = 0; i < 5; i++) await a.put({ guid: newGUID(), collection: 'history', datatype: 'visit', private: { text: 'old' + i } });
  await a.sync();
  await b.sync();
  assert.equal((await b.items('history')).length, 5);
  await new Promise((r) => setTimeout(r, 5));
  await b.deleteBefore('history', Date.now());
  await b.put({ guid: newGUID(), collection: 'history', datatype: 'visit', private: { text: 'new' } });
  await b.sync();
  await a.sync();
  assert.deepEqual(await texts(a, 'history'), ['new']);
  // The server forgot them too: a new device gets only the new one.
  const c = await device(token, key);
  await c.sync();
  assert.deepEqual(await texts(c, 'history'), ['new']);
});

await test('after the server loses a bucket, the devices push everything back', async () => {
  const token = bucket();
  const key = await create(new Client({ url, token }), passphrase, 'Main');
  const a = await device(token, key);
  await a.put({ guid: newGUID(), collection: 'todos', datatype: 'todo', private: { text: 'kept' } });
  await a.sync();
  const reset = await fetch(`${url}/test/reset?bucket=${token}`, { method: 'POST' });
  assert.equal(reset.status, 200);
  await a.sync();
  const b = await device(token, key);
  await b.sync();
  assert.deepEqual(await texts(b, 'todos'), ['kept']);
});

await test('look, and a device that holds the key checks, changes and adds passphrases', async () => {
  const token = bucket();
  const c = new Client({ url, token });
  assert.equal(await look(c), 'new');
  const key = await create(c, passphrase, 'Main');
  assert.equal(await look(c), 'keyed');
  const a = await device(token, key);
  await a.sync();
  await a.checkPassphrase(passphrase);
  await assert.rejects(a.checkPassphrase('wrong'), PassphraseError);
  const { code, passphrase: made } = await a.addBackupCode('Printed');
  assert.ok(made.backupCode && made.label === 'Printed' && Math.abs(made.created.getTime() - Date.now()) < 60_000);
  await a.setPassphrase('a second passphrase', 'Main');
  await a.sync();
  const ps = await a.passphrases();
  assert.deepEqual(ps.map((p) => [p.label, p.backupCode]).sort(), [['Main', false], ['Printed', true]]);
  await assert.rejects(join(c, passphrase), PassphraseError);
  for (const p of ['a second passphrase', code]) assert.equal((await join(c, p)).id, key.id);
  const plain = await device(bucket(), undefined);
  await plain.put({ guid: newGUID(), collection: 'todos', datatype: 'todo', private: { text: 'plain' } });
  await plain.sync();
  await assert.rejects(plain.checkPassphrase('x'), NoKeyError);
});

await test('a forgotten passphrase: join with the code as typed, set a new one, and swap the code', async () => {
  const token = bucket();
  const c = new Client({ url, token });
  const key = await create(c, 'forgotten', 'Main');
  const a = await device(token, key);
  await a.sync();
  const { code, passphrase: first } = await a.addBackupCode('Backup, 22 Nov');
  await a.checkPassphrase(code);
  await a.sync();
  const typed = code.toLowerCase().replaceAll('-', '').replaceAll('0', 'o').replaceAll('1', 'l');
  const k = await join(c, typed);
  assert.equal(k.id, key.id);
  const b = await device(token, k);
  await b.sync();
  await b.setPassphrase('remembered', 'Main');
  const { passphrase: second } = await b.addBackupCode('Backup, 23 Nov');
  await b.removePassphrase(first.guid);
  await assert.rejects(b.removePassphrase(first.guid), NoCopyError);
  await b.sync();
  await a.sync();
  const ps = await a.passphrases();
  assert.deepEqual(ps.map((p) => [p.label, p.backupCode, p.guid === second.guid]).sort(), [['Backup, 23 Nov', true, true], ['Main', false, false]]);
  assert.ok(ps.every((p) => p.created instanceof Date));
  await assert.rejects(join(c, code), PassphraseError);
  assert.equal((await join(c, 'remembered')).id, key.id);
});

await test('a bucket with no copy of the key left is reset: the device stops and pushes nothing', async () => {
  const token = bucket();
  const key = await create(new Client({ url, token }), passphrase, 'Main');
  const a = await device(token, key);
  await a.sync();
  for (const copy of await a.items(LibraryCollection)) await a.delete(LibraryCollection, copy.guid);
  await a.put({ guid: newGUID(), collection: 'todos', datatype: 'todo', private: { text: 'mine' } });
  await a.sync();
  const before = (await new Client({ url, token }).pull({}, 0)).items.length;
  const reset = await fetch(`${url}/test/reset?bucket=${token}`, { method: 'POST' });
  assert.equal(reset.status, 200);
  await a.put({ guid: newGUID(), collection: 'todos', datatype: 'todo', private: { text: 'after' } });
  for (let i = 0; i < 2; i++) await assert.rejects(a.sync(), BucketResetError);
  assert.equal((await new Client({ url, token }).pull({}, 0)).items.length, before);
});

await test('items under another key are locked, forged ones rejected', async () => {
  const token = bucket();
  const key = await create(new Client({ url, token }), passphrase, 'Main');
  const a = await device(token, key);
  await a.sync();
  const raw = new Client({ url, token });
  const base = { guid: newGUID(), collection: 'todos', datatype: 'todo', deleted: false, timestamp: Date.now() };
  await raw.push([DataKey.create().seal({ ...base, guid: newGUID(), private: { text: 'other key' } })]);
  const forged = key.seal({ ...base, guid: newGUID(), private: { text: 'real' } });
  await raw.push([{ ...forged, timestamp: forged.timestamp + 1 }]);
  await raw.push([{ ...base, guid: newGUID(), private: { text: 'plain' } }]);
  await assert.rejects(a.sync(), (e) => e instanceof RejectedError && e.items.length === 2 && e.changed.has('todos')); // the locked one
  assert.deepEqual(await texts(a, 'todos'), []);
  assert.equal((await a.locked('todos')).length, 1);
});

await test('the same thing made on two devices, TypeScript and Go, is one item', async () => {
  const token = bucket();
  const key = await create(new Client({ url, token }), passphrase, 'Main');
  const a = await device(token, key), b = await device(token, key);
  const [milk] = await a.put({ guid: newGUID(), collection: 'todos', datatype: 'todo', private: { text: 'milk', n: [1, 2.5] } });
  await b.put({ guid: newGUID(), collection: 'todos', datatype: 'todo', private: { n: [1, 2.5], text: 'milk' } });
  await b.put({ guid: newGUID(), collection: 'todos', datatype: 'todo', private: { text: 'eggs' } });
  await a.sync();
  await b.sync(); // b finds a's milk in its pull, and drops its own
  await a.sync();
  for (const r of [a, b]) assert.deepEqual(await texts(r, 'todos'), ['eggs', 'milk']);
  assert.equal((await b.items('todos')).find((it) => it.private.text === 'milk').guid, milk.guid);
  // A Go device that pulled before it made the same thing has it refused as identity-taken,
  // and takes the server's: its canonical JSON and identity are the TypeScript device's.
  const out = execFileSync(path(bin, 'device'), ['sync', url, token, passphrase], {
    input: JSON.stringify([{ guid: newGUID(), collection: 'todos', datatype: 'todo', private: { text: 'eggs', } }]),
  });
  const seen = JSON.parse(out.toString());
  assert.deepEqual(seen.map((it) => it.private.text).sort(), ['eggs', 'milk']);
  await a.sync();
  assert.deepEqual(await texts(a, 'todos'), ['eggs', 'milk']);
});

await test('a Go device reads what a TypeScript device wrote, and writes back', async () => {
  const token = bucket();
  const key = await create(new Client({ url, token }), passphrase, 'Main');
  const a = await device(token, key, { sealPublic: ['todo'] });
  await a.put({ guid: newGUID(), collection: 'todos', datatype: 'todo', public: { order: 'V', t: 'a<b&c é' }, private: { text: 'from ts', n: [1, 2.5] } });
  await a.sync();
  const out = execFileSync(path(bin, 'device'), ['sync', url, token, passphrase], {
    input: JSON.stringify([{ guid: newGUID(), collection: 'todos', datatype: 'todo', public: { order: 'W' }, private: { text: 'from go' } }]),
  });
  const seen = JSON.parse(out.toString());
  const ts = seen.find((it) => it.private.text === 'from ts');
  assert.deepEqual(ts.private, { text: 'from ts', n: [1, 2.5] });
  assert.deepEqual(ts.public, { order: 'V', t: 'a<b&c é' });
  await a.sync();
  assert.deepEqual(await texts(a, 'todos'), ['from go', 'from ts']);
});

server.kill();
rmSync(bin, { recursive: true, force: true });
console.log(`sync: all ${n} tests pass against the Go server`);
