// What a report may contain. Everything else is refused or removed.

export const MAX_BODY = 128 * 1024

const LIMITS = { version: 40, android: 40, phone: 80, note: 2000, log: 60_000 }

// The app should never put these in a log. This is the safety net for when it does by mistake.
const PRIVATE = [
  [/\b(?:content|file|https?):\/\/[^\s"')]+/gi, '[link]'],
  [/[^\s"'/\\:(]*\.(?:mp4|mov|mkv|webm|3gpp?|avi|m4v|ts|heic|jpe?g|png|gif|dng)\b/gi, '[file]'],
  [/\/(?:storage|sdcard|data|mnt)\/[^\n"')]*/gi, '[path]'],
  [/[\w.+-]+@[\w-]+\.[\w.-]+/g, '[email]'],
  [/[-+]?\d{1,2}\.\d{4,}\s*[,;/ ]?\s*[-+]\d{1,3}\.\d{4,}|[-+]?\d{1,2}\.\d{4,}\s*[,;]\s*\d{1,3}\.\d{4,}/g, '[place]'],
]

export const scrub = (text) => PRIVATE.reduce((t, [pattern, label]) => t.replace(pattern, label), text)

/** Returns a clean report, or null when it is not one. */
export function parse(body) {
  let raw
  try { raw = JSON.parse(body) } catch { return null }
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const report = {}
  for (const [key, max] of Object.entries(LIMITS)) {
    const value = raw[key] ?? ''
    if (typeof value !== 'string' || value.length > max) return null
    // No control characters except new lines and tabs, and one line only for the short fields.
    const clean = value.replace(/\r\n?/g, '\n').replace(/[\x00-\x08\x0b-\x1f\x7f]/g, '').trim()
    report[key] = key === 'note' || key === 'log' ? clean : clean.replace(/\s+/g, ' ')
  }
  if (!report.log && !report.note) return null
  report.log = scrub(report.log)
  return report
}
