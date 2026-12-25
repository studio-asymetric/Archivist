# Archivist problem reports

A small server that receives problem reports from the app and emails each one. It runs at https://reports.asymetric.studio, from the branch `reports`.

A report can arrive in two ways: straight from the app, or through the page on this site, which shows everything and sends it when the person presses Send.

## Straight from the app

`POST https://reports.asymetric.studio/v1/reports` with `Content-Type: application/json` and this body, in UTF-8, at most 128 KB. No key or sign-in.

```json
{
  "version": "1.0 (1)",
  "android": "16 (SDK 36)",
  "phone": "Google Pixel 9",
  "log": "plain text, one event per line",
  "note": "what the person wrote",
  "crash": "java.lang.IllegalStateException: ...\n\tat app.archivist..."
}
```

All values are strings, and any can be left out, but one of `log`, `note` and `crash` must have text. Limits in characters: `version` and `android` 40, `phone` 80, `note` 2,000, `log` 60,000, `crash` 20,000. A longer value refuses the whole report, so cut it first.

A report with `crash` counts as a crash. Send the full stack trace, starting with the error's class name. Repeats of a crash in the same version are counted on one report, whatever their messages and line numbers. The first is emailed, then the 10th, 100th and 1000th. A repeat keeps the log of the first.

| Answer | Body | What to do |
|---|---|---|
| 201 | `{"id":"QGBRYZ"}` | Sent. Repeats of a crash get the same id |
| 400 | `{"error":"..."}` | Not valid or a value is too long. Don't retry |
| 413 | `{"error":"..."}` | Over 128 KB. Don't retry |
| 415 | `{"error":"..."}` | Wrong `Content-Type`. Don't retry |
| 429 | `{"error":"..."}` | Limit reached: 6 reports or 20 crashes an hour from one address. Try again after an hour |
| 5xx or no answer | anything | Try again later |

Leave out file names, folders, locations and links. `report.js` also removes them from `log` and `crash`. The `note` is kept as written.

## Through the page

The app opens `https://reports.asymetric.studio/#r=<code>`, where `<code>` is the same JSON with only `version`, `android`, `phone` and `log`, gzipped, then base64url without padding. Browsers never send the part after `#`. Keep the log to the newest 20,000 characters, so the address stays short.

## Settings

| Variable | Meaning |
|---|---|
| `SMTP_HOST`, `SMTP_PORT`, `SMTP_USER`, `SMTP_PASS` | The mailbox that sends. The port is 465 unless set. For Brevo: `smtp-relay.brevo.com`, 587 |
| `MAIL_FROM` | Sender address. It must be allowed by the mail provider. `SMTP_USER` unless set |
| `MAIL_TO` | Who gets the reports |
| `READ_PASSWORD` | Opens the list at `/reports`. Any user name works |
| `SITE` | This site's address, for the link in the email |

Reports that arrive before email works are kept and emailed later. Everything is deleted after 90 days. Sender addresses are never stored. The database is `/data/reports.sqlite`, so `/data` must be a volume.

## Run it

```sh
npm install
npm test
npm start
```
