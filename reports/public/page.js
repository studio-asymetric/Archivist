// The app has no internet permission, so it opens this page with the report in the part of the address
// after "#r=". Browsers keep that part to themselves. The report leaves the phone only on Send.
import { scrub } from '/report.js'

const $ = (id) => document.getElementById(id)
const show = (id) => { for (const s of ['form', 'done', 'empty']) $(s).hidden = s !== id }

async function unpack(code) {
  const bytes = Uint8Array.from(atob(code.replace(/-/g, '+').replace(/_/g, '/')), (c) => c.charCodeAt(0))
  const stream = new Blob([bytes]).stream().pipeThrough(new DecompressionStream('gzip'))
  return JSON.parse(await new Response(stream).text())
}

async function open() {
  if (location.hash.startsWith('#r=')) {
    sessionStorage.setItem('report', location.hash.slice(3))
    // Out of the address bar and the browser history.
    history.replaceState(null, '', '/')
  }
  let report
  try {
    report = await unpack(sessionStorage.getItem('report'))
    report.log = scrub(report.log)
  } catch { return show('empty') }

  const about = [report.phone, `Android ${report.android}`, `Archivist ${report.version}`].join(', ')
  $('phone').textContent = about
  $('log').textContent = `${about}\n\n${report.log}`
  $('error').hidden = true
  show('form')

  $('form').onsubmit = async (event) => {
    event.preventDefault()
    $('send').disabled = true
    $('send').textContent = 'Sending'
    $('error').hidden = true
    let problem = 'It could not be sent. Check your connection and try again.'
    try {
      const { version, android, phone, log } = report
      const answer = await fetch('/v1/reports', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ version, android, phone, log, note: $('note').value }),
      })
      const result = await answer.json()
      if (answer.ok) {
        sessionStorage.removeItem('report')
        $('id').textContent = result.id
        show('done')
        return $('done').focus()
      }
      problem = `It was not sent. ${result.error}`
    } catch {} finally {
      $('send').disabled = false
      $('send').textContent = 'Send report'
    }
    $('error').textContent = problem
    $('error').hidden = false
  }
}

addEventListener('hashchange', open)
open()
