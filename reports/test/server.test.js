import { test, after } from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { DatabaseSync } from 'node:sqlite'
import { start } from '../server.js'
import { scrub } from '../report.js'

const apps = []
after(() => apps.forEach((a) => a.stop()))

async function run(options = {}) {
  const app = start({ data: ':memory:', port: 0, ...options })
  apps.push(app)
  await new Promise((done) => app.server.once('listening', done))
  const base = `http://127.0.0.1:${app.server.address().port}`
  return {
    app,
    get: (path, headers) => fetch(base + path, { headers }),
    post: (body, headers) => fetch(`${base}/v1/reports`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', ...headers },
      body: typeof body === 'string' ? body : JSON.stringify(body),
    }),
  }
}

const report = { version: '1.0', android: '16', phone: 'Google Pixel 9', note: 'It stopped', log: 'encoder failed' }
const login = (p) => ({ authorization: `Basic ${Buffer.from(`x:${p}`).toString('base64')}` })
const settle = () => new Promise((r) => setTimeout(r, 30))

test('a report is stored and emailed', async () => {
  const sent = []
  const s = await run({ send: async (m) => sent.push(m) })
  const answer = await s.post(report)
  assert.equal(answer.status, 201)
  const { id } = await answer.json()
  assert.match(id, /^[2-9A-Z]{6}$/)
  await settle()
  assert.equal(sent.length, 1)
  assert.match(sent[0].subject, /Pixel 9/)
  assert.match(sent[0].text, /It stopped[\s\S]*encoder failed/)
  await s.app.mail()
  assert.equal(sent.length, 1)
})

test('a report waits when email fails, then goes out', async () => {
  let up = false
  const sent = []
  const s = await run({ send: async (m) => { if (!up) throw new Error('down'); sent.push(m) } })
  assert.equal((await s.post(report)).status, 201)
  await settle()
  assert.equal(sent.length, 0)
  up = true
  await s.app.mail()
  assert.equal(sent.length, 1)
})

test('bad and oversized reports are refused', async () => {
  const s = await run()
  for (const bad of ['nope', '[]', '{}', { ...report, log: 5 }, { ...report, phone: 'x'.repeat(81) }]) {
    assert.equal((await s.post(bad)).status, 400)
  }
  assert.equal((await s.post({ ...report, log: 'x'.repeat(200_000) })).status, 413)
  assert.equal((await s.post(report, { 'Content-Type': 'text/plain' })).status, 415)
  assert.equal(s.app.db.prepare('SELECT count(*) n FROM reports').get().n, 0)
})

test('one sender cannot flood, and cannot dodge by faking an address', async () => {
  const s = await run()
  for (let i = 0; i < 6; i++) assert.equal((await s.post(report, { 'x-forwarded-for': `9.9.9.${i}, 1.1.1.1` })).status, 201)
  assert.equal((await s.post(report, { 'x-forwarded-for': '8.8.8.8, 1.1.1.1' })).status, 429)
  assert.equal((await s.post(report, { 'x-forwarded-for': '2.2.2.2' })).status, 201)
})

test('the list needs the password and shows text as text', async () => {
  const s = await run({ password: 'right' })
  await s.post({ ...report, note: '<script>alert(1)</script>' })
  assert.equal((await s.get('/reports')).status, 401)
  assert.equal((await s.get('/reports', login('wrong'))).status, 401)
  const page = await (await s.get('/reports', login('right'))).text()
  assert.ok(!page.includes('<script>alert'))
  assert.match(page, /alert\(1\)/)
  for (let i = 0; i < 10; i++) await s.get('/reports', login('wrong'))
  assert.equal((await s.get('/reports', login('right'))).status, 429)
  assert.equal((await (await run()).get('/reports')).status, 503)
})

test('private details are removed from the log', () => {
  const dirty = 'Open content://media/external/video/42 at /storage/emulated/0/DCIM/Camera/Anna birthday.mp4\nPXL_2026.mp4 failed at 48.14861,17.10770 for a@b.sk'
  const clean = scrub(dirty)
  for (const secret of ['external', 'Anna', 'DCIM', 'PXL', '48.14', 'a@b.sk']) assert.ok(!clean.includes(secret), clean)
  const useful = 'java.lang.IllegalStateException: codec c2.exynos.hevc 3840x2160 29.97 fps\n\tat app.archivist.Encoder.encode(Encoder.kt:135)'
  assert.equal(scrub(useful), useful)
})

const crash = (extra = '', line = 135, version = '1.0') => ({
  version, android: '16', phone: 'Google Pixel 9', log: 'started',
  crash: `java.lang.IllegalStateException: codec failed ${extra}\n\tat app.archivist.Encoder.encode(Encoder.kt:${line})\nCaused by: java.io.IOException: ${extra}\n\tat app.archivist.Media.open(Media.kt:20)`,
})

test('repeats of one crash make one report and few emails', async () => {
  const sent = []
  const s = await run({ send: async (m) => sent.push(m) })
  const ids = new Set()
  for (let i = 0; i < 10; i++) {
    const answer = await s.post(crash(`try ${i}`, 130 + i))
    assert.equal(answer.status, 201)
    ids.add((await answer.json()).id)
    await settle()
  }
  assert.equal(ids.size, 1)
  assert.deepEqual(sent.map((m) => /10 times/.test(m.subject)), [false, true])
  assert.match(sent[0].subject, /crash/)
  assert.match(sent[0].text, /Encoder\.encode/)
  await s.post(crash('', 135, '1.1'))
  await s.post({ ...crash(), crash: 'java.lang.OutOfMemoryError\n\tat app.archivist.Video.read(Video.kt:3)' })
  await settle()
  assert.equal(sent.length, 4)
})

test('a crashing phone can still send a report by hand', async () => {
  const s = await run()
  for (let i = 0; i < 20; i++) assert.equal((await s.post(crash())).status, 201)
  assert.equal((await s.post(crash())).status, 429)
  assert.equal((await s.post(report)).status, 201)
})

test('private details are removed from a crash too', async () => {
  const s = await run()
  await s.post(crash('/storage/emulated/0/DCIM/Anna.mp4'))
  const row = s.app.db.prepare('SELECT * FROM reports').get()
  assert.ok(!/Anna|DCIM/.test(row.crash), row.crash)
})

test('a database from the first version still opens', async () => {
  const file = join(mkdtempSync(join(tmpdir(), 'reports-')), 'old.sqlite')
  const old = new DatabaseSync(file)
  old.exec(`CREATE TABLE reports (id TEXT PRIMARY KEY, at INTEGER NOT NULL, version TEXT, android TEXT,
    phone TEXT, note TEXT, log TEXT, mailed INTEGER NOT NULL DEFAULT 0)`)
  old.prepare("INSERT INTO reports VALUES ('OLDONE', ?, '1', '16', 'p', 'n', 'l', 0)").run(Date.now())
  old.close()
  const sent = []
  const s = await run({ data: file, send: async (m) => sent.push(m) })
  await settle()
  assert.match(sent[0].subject, /problem OLDONE/)
  assert.equal((await s.post(crash())).status, 201)
})

test('old reports are deleted', async () => {
  const s = await run()
  await s.post(report)
  s.app.db.prepare('UPDATE reports SET at = ?').run(Date.now() - 91 * 24 * 3600_000)
  s.app.tidy()
  assert.equal(s.app.db.prepare('SELECT count(*) n FROM reports').get().n, 0)
})
