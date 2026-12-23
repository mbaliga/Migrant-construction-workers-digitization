# Signing in on the web

The pages at `app.ankita.support`: who are you, sign in, and the first page each person sees. The beta server serves them itself
(`deploy/Caddyfile`), with the API under the same name, so nothing here works until that server is up. The public site stays a separate,
static thing that collects nothing.

```sh
node web/build.mjs      # writes web/dist. Node 20 or newer, no packages to install.
```

| Who | How they sign in | What they see |
|---|---|---|
| Worker | Phone number and a code, or a PIN. On a shared phone also the last digits of the card. Without a phone, a code from staff once, then card number and PIN | Whether the card is good and until when, where our team met them, their claims, what they can ask for now and later, make a PIN |
| Field tech | Employee code, plus a one-time code the first time in a browser | Their week, cards to renew soon in their area, one worker at a time by card or phone number, and a sign-in code for a worker without a phone. Check-in and forms stay in the app. |
| Office | Work address and password (beta only) | Every measure with its trend and the change from the period before, the funnel, renewals, waiting claims, home states, the field team, one-time codes for field techs, and each worker's record (shortened until a reason is given) |

[`docs/SIGN_IN.md`](../docs/SIGN_IN.md) is the contract with the server. A session lives in one browser tab and ends when the tab closes.

| File | What it holds |
|---|---|
| `web.config.json` | `beta`: shows the test notice and the office password form. Set it to `false` for a real server. |
| `src/text/<language>.json` | Every word of the worker, field and sign-in pages, in the site's eight languages. `en.json` leads. |
| `src/site-lines.json` | Lines borrowed from `site/src/text`, so both say the same thing |
| `src/app.js` | Signing in, the worker's and the field tech's pages |
| `src/office.js` | The office page, in English only. Drawn with D3 (`src/vendor`, ISC licence), loaded only there. |
| `src/web.css` | Added after `site/src/site.css`. The look is [`site/BRAND.md`](../site/BRAND.md). |
| `test/browser.mjs` | Signs in as all three in a real Chrome. The *Beta server* workflow runs it against the whole server. |

**The seven translations are machine drafts,** like the site's, and every page says so until `reviewed` is set in `site/src/languages.json`.
After changing a word, cut the fonts again (the build stops if you forget): `python3 site/tools/fonts.py <folder> web`, see `site/README.md`.

Home states are drawn as one square each instead of a map with borders: small states stay readable on a phone, and no boundary is drawn.
Benefit amounts are never shown, because they have not been checked with the board.

## Opening it to people

1. The server is up and `https://app.ankita.support` opens (`docs/BETA_DEPLOY.md`).
2. Sign in once as each of the three.
3. In `site/site.config.json` set `open: true` for the doors to open. The public site's "Not open yet" becomes a button.
