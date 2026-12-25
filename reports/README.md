# Archivist problem reports

A small server that receives problem reports from the app and emails each one. It runs at https://reports.asymetric.studio, from the branch `reports`.

The app has no internet permission. **Send report** opens this site in the browser instead, with the report packed into the part of the address after `#`, which browsers never send. The person sees everything, can add a message, and presses Send.

## What the app opens

`https://reports.asymetric.studio/#r=<code>`, where `<code>` is this JSON in UTF-8, gzipped, then base64url without padding:

```json
{
  "version": "1.0 (1)",
  "android": "16 (SDK 36)",
  "phone": "Google Pixel 9",
  "log": "plain text, one event per line"
}
```

All values are strings. Limits in characters: `version` and `android` 40, `phone` 80, `log` 60,000. Keep the log to the newest 20,000 characters, so the address stays short. Leave out file names, folders, locations and links. `report.js` also removes them, on the page and again on the server.

## Settings

| Variable | Meaning |
|---|---|
| `SMTP_HOST`, `SMTP_PORT`, `SMTP_USER`, `SMTP_PASS` | The mailbox that sends. The port is 465 unless set |
| `MAIL_FROM` | Sender address. `SMTP_USER` unless set |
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
