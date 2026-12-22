# ankita.support

The public website. Plain HTML, one stylesheet, one small script, one 16 KB font. No forms, cookies or tracking.

```sh
node site/build.mjs      # writes site/dist (served) and site/preview/index.html (one file, for review)
```

Node 20 or newer, no packages to install.

| File | What it holds |
|---|---|
| `site.config.json` | NGO name, contacts, complaint officer, privacy approval and which sign-in doors are open. Empty values show an honest "not ready yet" line, and the build lists them. |
| `src/pages.mjs` | Every word on the site |
| `src/wall.mjs` | The brick wall drawing and the logo mark |
| `src/site.css`, `src/site.js` | Look, light and dark, the three doors |
| `wrangler.jsonc` | Cloudflare Workers static assets |

## Opening a sign-in door

Set `open: true` and a `url` for that door in `site.config.json`, then build. Until then the page says "Not open yet".
Never add a form here that collects a phone number, Aadhaar or any other detail: sign-in belongs to the apps and the API.

## Still to do

- `/.well-known/assetlinks.json` for the field app's invite links. It needs the Play app-signing SHA-256
  (docs/PLAY_RELEASE.md), so it is left out on purpose.
- Telugu and Hindi pages, reviewed by native speakers.
- The privacy notice is a draft until the NGO approves it. Then set `privacy.approved` to `true` and update the date.

## Where the facts come from

- Who can register, the scheme names, the office contacts and the renewal fee: the board's website, tbocwwb.telangana.gov.in.
- Fees, papers and the nominee rule: Form XXVII, in `docs/forms`.
- What the apps collect and how deletion works: `docs/PLAY_RELEASE.md`, `docs/crypto.md`, `docs/DECISIONS.md`.

Scheme amounts are left out on purpose, because the board changes them.
