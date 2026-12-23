# ankita.support

The public website, in eight languages: Telugu, Hindi, Urdu, Odia, Bhojpuri, Kannada, Tamil and English.
Plain HTML, one stylesheet, one small script. No forms, no cookies, no tracking.

```sh
node site/build.mjs      # writes site/dist (served) and site/preview/index.html (one file, for review)
```

Node 20 or newer, no packages to install. The look is written down in [BRAND.md](BRAND.md).

| File | What it holds |
|---|---|
| `src/text/<language>.json` | Every word on the site. `en.json` leads, and the others have the same lines in the same order. |
| `src/text/NOTES.md` | Rules for translators, and what each welfare word means |
| `src/languages.json` | The languages, their voices, and whether a native speaker has checked them |
| `src/pages.mjs` | Which line and which picture goes where |
| `src/art.mjs` | The mark and the small signs, and how a page asks for a picture |
| `art/` | Every picture: `pictures.mjs` says what is in each one, `kit.mjs` holds the colours and tools, `solid.mjs` gives them sides and shadows. `cd site/art && npm install && npm run build` redraws them into `src/pictures.json`; the site build itself needs no packages. |
| `src/numbers.json` | The public counts on the home page and `/<language>/numbers`, already rounded down |
| `src/site.css`, `src/site.js` | The look; remembering the language, the Listen button, the count-up and the month chart |
| `site.config.json` | NGO name, contacts, complaint officer, privacy approval and which sign-in doors are open. Empty values show an honest "soon" line, and the build lists them. |
| `wrangler.jsonc` | Cloudflare Workers static assets |

## Addresses

`/` asks for a language and remembers it on the phone. After that it opens that language; `/#pick` always shows the choice.
Every language has its own address, such as `/te/` or `/ur/register`. `/privacy` and `/join` also work without a language,
because the Play listing and the invite SMS point to them.

## Changing words

1. Change the line in `en.json` and in all seven other files. Keep the numbers the same: the build stops if they differ.
2. Cut the fonts again, because they hold only the letters the site uses. The build stops if you forget.

```sh
pip install fonttools brotli uharfbuzz
python3 site/tools/fonts.py <folder>         # the unpacked @fontsource-variable packages: anek-latin, -devanagari,
python3 site/tools/check_fonts.py <folder>   # -telugu, -kannada, -tamil, -odia and noto-nastaliq-urdu
```

## Updating the numbers

`src/numbers.json` holds **rounded counts only**. This repository is public, so never put the NGO's worksheet, a row from it, a name, or
an exact count here. Count outside the repository, then round every figure down: totals to a thousand, districts to a hundred, months to ten.
The build stops if a figure is not rounded or is under ten.

1. Change the counts and `counted_on` in `src/numbers.json`. The last month is drawn as unfinished while it is the month of `counted_on`.
2. Change the date in `num_p`, and the two small counts in `month_p`, in all eight text files. When the month changes, change `month_now` too.
   Then cut the fonts again.

What the figures mean, and must keep meaning: *signed up* is a row in the camp records, *approved* is a new card the board approved (renewals
are not counted), *received* is only what the camps wrote down, and *kinds of benefits* is how many this site explains. The records do not say
what money anyone got, so the site must not say it either.

## Reviewing a language

**The seven translations are machine drafts.** They were checked by translating them back into English, which is not enough for
people who may spend money on what they read. A native speaker who talks to workers should read each one aloud. Then set
`reviewed` to `true` for that language in `src/languages.json`, and the "still checking" line goes away.

## The Listen button

It uses the voice built into the phone, and shows only when the phone has one. Android has voices for Telugu, Hindi, Urdu, Kannada,
Tamil and English. Bhojpuri is read by the Hindi voice. Urdu falls back to the Hindi voice reading the Hindi lines.
There is no Odia voice, so Odia needs recordings: save them as `src/audio/or/<page>.mp3` (`home.mp3`, `register.mp3` and so on) and
the button appears by itself. A recording is used ahead of the phone's voice in any language.

## Opening a sign-in door

The addresses are ready in `site.config.json`. When the server is up and sign-in has been tried there, set `open: true` for a door and build.
Until then the page says "Not open yet". `{lang}` becomes the language of the page. The sign-in pages themselves live in [`../web`](../web/README.md).
Never add a form here that collects a phone number, Aadhaar or any other detail: sign-in belongs to the apps and the API.

## Putting it live

Nothing here deploys by itself. The domain's nameservers have to point to Cloudflare first. Then, in the Cloudflare dashboard:

1. Workers & Pages, Create application, GitHub, and pick this repository.
2. Project name `ankita-support`, production branch as agreed, root directory `site`.
3. Build command `node build.mjs`, deploy command `npx wrangler deploy`.

The deploy attaches ankita.support and www.ankita.support by itself, from `wrangler.jsonc`. After that, every push to the production
branch updates the site. In the domain's settings, turn on Always Use HTTPS, and turn off Email Address Obfuscation so that
Cloudflare adds no script of its own to the pages.

## Still to do

- `/.well-known/assetlinks.json` for the field app's invite links. It needs the Play app-signing SHA-256
  (docs/PLAY_RELEASE.md), so it is left out on purpose.
- A native speaker's check of each language, and the Odia recordings.
- The privacy notice is a draft until the NGO approves it. Then set `privacy.approved` to `true` and update the date.

## Where the facts come from

- Who can register, the benefit names, the office contacts and the renewal fee: the board's website, tbocwwb.telangana.gov.in.
- The board's phone numbers: the two 040 numbers are on its contact page (`new_contact_us.html`). The free number is only in question 16 of
  its two FAQ pages (`new_FAQs.html`, `modified_FAQS.html`), so the 040 numbers come first. Read on 23 December 2026 from stored, undated
  copies; nobody has rung them yet.
- Fees, papers and the nominee rule: Form XXVII, in `docs/forms`.
- The helplines 112, 181 and 1930: the National Commission for Women's helpline list, ncw.gov.in.
- What the apps collect and how deletion works: `docs/PLAY_RELEASE.md`, `docs/crypto.md`, `docs/DECISIONS.md`.

Benefit amounts are left out on purpose, because the board changes them.
