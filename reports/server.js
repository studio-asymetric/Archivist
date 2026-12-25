import { createServer } from 'node:http'
import { readFileSync } from 'node:fs'
import { randomInt, createHash, timingSafeEqual } from 'node:crypto'
import { DatabaseSync } from 'node:sqlite'
import { pathToFileURL } from 'node:url'
import nodemailer from 'nodemailer'
import { MAX_BODY, parse, sameness } from './report.js'

const HOUR = 3600_000
const DAY = 24 * HOUR
const KEEP_DAYS = 90

const STATIC = {
  '/': ['index.html', 'text/html; charset=utf-8'],
  // The page cleans the log with the same code, before anything is sent.
  '/report.js': ['../report.js', 'text/javascript; charset=utf-8'],
  '/page.js': ['page.js', 'text/javascript; charset=utf-8'],
  '/style.css': ['style.css', 'text/css; charset=utf-8'],
  '/icon.svg': ['icon.svg', 'image/svg+xml'],
  '/head.woff2': ['head.woff2', 'font/woff2'],
}

const HEADERS = {
  'Content-Security-Policy': "default-src 'none'; script-src 'self'; style-src 'self'; font-src 'self'; img-src 'self'; connect-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'",
  'Referrer-Policy': 'no-referrer',
  'X-Content-Type-Options': 'nosniff',
  'X-Robots-Tag': 'noindex',
  'Strict-Transport-Security': 'max-age=31536000',
}

const html = (s) => String(s).replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`)
const when = (ms) => new Date(ms).toISOString().slice(0, 16).replace('T', ' ') + ' UTC'
const hash = (s) => createHash('sha256').update(s).digest()

/** Counts per key in memory only, so no address is ever written down. */
function limiter(max, window) {
  const seen = new Map()
  return {
    full(key) {
      const now = Date.now()
      for (const [k, v] of seen) if (v.until <= now) seen.delete(k)
      return (seen.get(key)?.count ?? 0) >= max
    },
    add(key) {
      const entry = seen.get(key) ?? { count: 0, until: Date.now() + window }
      entry.count++
      seen.set(key, entry)
    },
  }
}

export function mailFrom(env) {
  if (!env.SMTP_HOST || !env.MAIL_TO) return null
  const port = Number(env.SMTP_PORT || 465)
  const transport = nodemailer.createTransport({
    host: env.SMTP_HOST,
    port,
    secure: port === 465,
    requireTLS: port !== 465 && env.SMTP_INSECURE !== 'yes',
    auth: env.SMTP_USER ? { user: env.SMTP_USER, pass: env.SMTP_PASS } : undefined,
    connectionTimeout: 15_000,
    socketTimeout: 30_000,
  })
  return (message) => transport.sendMail({ from: env.MAIL_FROM || env.SMTP_USER, to: env.MAIL_TO, ...message })
}

export function start({ data, port, password, send, site = '', retry = 5 * 60_000 }) {
  const db = new DatabaseSync(data)
  db.exec(`PRAGMA journal_mode = WAL; PRAGMA secure_delete = ON;
    CREATE TABLE IF NOT EXISTS reports (id TEXT PRIMARY KEY, at INTEGER NOT NULL, version TEXT, android TEXT,
      phone TEXT, note TEXT, log TEXT, mailed INTEGER NOT NULL DEFAULT 0)`)
  // Added later. "same" is the same for every repeat of one crash, and "seen" counts them.
  const columns = db.prepare('PRAGMA table_info(reports)').all().map((c) => c.name)
  for (const [name, type] of [['crash', "TEXT NOT NULL DEFAULT ''"], ['same', 'TEXT'], ['seen', 'INTEGER NOT NULL DEFAULT 1']]) {
    if (!columns.includes(name)) db.exec(`ALTER TABLE reports ADD COLUMN ${name} ${type}`)
  }
  db.exec('CREATE UNIQUE INDEX IF NOT EXISTS one_per_crash ON reports (same) WHERE same IS NOT NULL')
  const files = Object.fromEntries(Object.entries(STATIC).map(([path, [file, type]]) =>
    [path, { type, body: readFileSync(new URL(`public/${file}`, import.meta.url)) }]))

  // Crashes are counted apart, so a phone that keeps crashing can still send a report by hand.
  const limits = {
    report: { sender: limiter(6, HOUR), everyone: limiter(200, DAY) },
    crash: { sender: limiter(20, HOUR), everyone: limiter(1000, DAY) },
  }
  const wrongPasswords = limiter(10, HOUR)

  let mailing = false
  /** Emails every report that has not gone out yet, so nothing is lost while mail is down or not set up. */
  async function mail() {
    if (!send || mailing) return
    mailing = true
    try {
      for (const r of db.prepare('SELECT * FROM reports WHERE mailed = 0 ORDER BY at').all()) {
        await send({
          subject: `Archivist ${r.crash ? 'crash' : 'problem'} ${r.id}${r.seen > 1 ? `, ${r.seen} times` : ''}: ${r.phone || 'unknown phone'}`,
          text: [
            r.crash
              ? `Archivist crashed and sent this by itself.${r.seen > 1 ? ` It has now happened ${r.seen} times. The details are from the first time.` : ' You get another email if it happens 10, 100 or 1000 times.'}`
              : r.note ? `They wrote:\n${r.note}` : 'They wrote nothing.',
            `Report ${r.id}, ${when(r.at)}\nPhone: ${r.phone}\nAndroid: ${r.android}\nArchivist: ${r.version}`,
            r.crash && `Crash:\n${r.crash}`,
            `Log:\n${r.log || '(empty)'}`,
            site && `All reports: ${site}/reports`,
          ].filter(Boolean).join('\n\n'),
        })
        db.prepare('UPDATE reports SET mailed = 1 WHERE id = ? AND seen = ?').run(r.id, r.seen)
        // Seen again while the email went out. Only 10, 100 and so on need another one.
        db.prepare('UPDATE reports SET mailed = 1 WHERE id = ? AND seen NOT IN (10, 100, 1000, 10000)').run(r.id)
      }
    } catch (e) {
      // The code only: a full mail error can hold addresses.
      console.error('Email not sent, will try again:', e.code ?? e.name, e.responseCode ?? '')
    } finally {
      mailing = false
    }
  }

  const tidy = () => db.prepare('DELETE FROM reports WHERE at < ?').run(Date.now() - KEEP_DAYS * DAY)
  tidy()
  mail()
  const timers = [setInterval(mail, retry), setInterval(tidy, HOUR)]

  function add(report) {
    const same = report.crash ? hash(sameness(report)).toString('hex') : null
    const known = same && db.prepare(`UPDATE reports SET seen = seen + 1, at = ?,
      mailed = CASE WHEN seen + 1 IN (10, 100, 1000, 10000) THEN 0 ELSE mailed END
      WHERE same = ? RETURNING id`).get(Date.now(), same)
    if (known) return known.id
    const letters = '23456789ABCDEFGHJKMNPQRSTUVWXYZ'
    const id = Array.from({ length: 6 }, () => letters[randomInt(letters.length)]).join('')
    db.prepare('INSERT INTO reports (id, at, version, android, phone, note, log, crash, same) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)')
      .run(id, Date.now(), report.version, report.android, report.phone, report.note, report.log, report.crash, same)
    return id
  }

  function list() {
    const rows = db.prepare('SELECT * FROM reports ORDER BY at DESC').all()
    return `<!DOCTYPE html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Archivist reports</title><link rel="icon" href="/icon.svg"><link rel="stylesheet" href="/style.css">
<main><h1>Problem reports</h1><p>${rows.length || 'No'} report${rows.length === 1 ? '' : 's'}. Each is deleted after ${KEEP_DAYS} days.</p>
${send ? '' : '<p class="warn">Email is not set up yet. Reports are kept here and will be emailed once it is.</p>'}
${rows.map((r) => `<details class="card"><summary><b>${html(r.crash ? `Crash: ${r.crash.split('\n')[0].slice(0, 160)}` : r.note.slice(0, 120) || 'No message')}</b>
<small>${r.id} · ${html(r.phone)} · Android ${html(r.android)} · Archivist ${html(r.version)} · ${when(r.at)}${r.seen > 1 ? ` · ${r.seen} times` : ''}${r.mailed ? '' : ' · not emailed'}</small></summary>
${r.note.length > 120 ? `<p>${html(r.note)}</p>` : ''}<pre>${html([r.crash, r.log].filter(Boolean).join('\n\n'))}</pre></details>`).join('\n')}</main></html>`
  }

  const server = createServer((req, res) => {
    const reply = (status, body, type = 'application/json', extra = {}) => {
      res.writeHead(status, { ...HEADERS, 'Content-Type': type, 'Cache-Control': 'no-store', ...extra })
      res.end(req.method === 'HEAD' ? undefined : type === 'application/json' ? JSON.stringify(body) : body)
    }
    const path = req.url.split('?')[0]
    // The proxy adds the real address last. Anything before it is the sender's own claim.
    const sender = (req.headers['x-forwarded-for'] ?? req.socket.remoteAddress ?? '').split(',').at(-1).trim()

    if (path === '/v1/reports') {
      if (req.method !== 'POST') return reply(405, { error: 'Use POST.' })
      // Browsers refuse to send this type from another site without asking first, and we never say yes.
      if (!/^application\/json\b/i.test(req.headers['content-type'] ?? '')) return reply(415, { error: 'Send JSON.' })
      const parts = []
      let size = 0
      req.on('data', (part) => {
        size += part.length
        if (size <= MAX_BODY) parts.push(part)
      })
      req.on('end', () => {
        if (size > MAX_BODY) return reply(413, { error: 'The report is too long.' })
        const report = parse(Buffer.concat(parts).toString('utf8'))
        if (!report) return reply(400, { error: 'This is not a valid report.' })
        const limit = report.crash ? limits.crash : limits.report
        if (limit.sender.full(sender) || limit.everyone.full('all')) return reply(429, { error: 'Too many reports. Try again later.' })
        limit.sender.add(sender)
        limit.everyone.add('all')
        reply(201, { id: add(report) })
        mail()
      })
      return
    }

    if (req.method !== 'GET' && req.method !== 'HEAD') return reply(405, { error: 'Not allowed.' })
    if (path === '/health') return reply(200, { ok: true })

    if (path === '/reports') {
      if (!password) return reply(503, 'Set READ_PASSWORD to open the list of reports.', 'text/plain; charset=utf-8')
      if (wrongPasswords.full(sender)) return reply(429, 'Too many wrong passwords. Try again in an hour.', 'text/plain; charset=utf-8')
      const [, code] = (req.headers.authorization ?? '').match(/^Basic (.+)$/) ?? []
      const given = code && Buffer.from(code, 'base64').toString('utf8').split(':').slice(1).join(':')
      if (!given || !timingSafeEqual(hash(given), hash(password))) {
        if (given) wrongPasswords.add(sender)
        return reply(401, 'Password needed.', 'text/plain; charset=utf-8', { 'WWW-Authenticate': 'Basic realm="Archivist reports"' })
      }
      return reply(200, list(), 'text/html; charset=utf-8')
    }

    const file = files[path]
    if (!file) return reply(404, 'Not found.', 'text/plain; charset=utf-8')
    reply(200, file.body, file.type, { 'Cache-Control': 'no-cache' })
  })
  server.requestTimeout = 20_000
  server.listen(port)

  return {
    server, db, mail, tidy,
    stop: () => { timers.forEach(clearInterval); server.close(); server.closeAllConnections(); db.close() },
  }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  const env = process.env
  const app = start({
    data: env.DATA || 'reports.sqlite',
    port: Number(env.PORT || 3000),
    password: env.READ_PASSWORD,
    site: env.SITE,
    send: mailFrom(env),
  })
  console.log(`Ready. Email ${env.SMTP_HOST && env.MAIL_TO ? 'on' : 'off'}, list ${env.READ_PASSWORD ? 'on' : 'off'}.`)
  for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => { app.stop(); process.exit(0) })
}
