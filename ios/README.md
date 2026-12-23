# Ankita for iPhone

The worker app: sign in, what you can get, claims, your card, nominee, family, details, permissions, help and spoken questions, in eight languages.
SwiftUI for iPhones with iOS 16 or newer, with no outside packages. The beta and the TestFlight steps are in [`docs/IOS_BETA.md`](../docs/IOS_BETA.md).

Open `Ankita.xcodeproj` in Xcode 26, or push: the *iPhone* workflow builds it, tests it and keeps a picture of every screen.

| Where | What |
|---|---|
| `Config/Base.xcconfig` | App ID, server, trial notice, version |
| `Ankita/Core` | The server's API, the sample people, the rules, words, dates and speech |
| `Ankita/UI` | Colours, letters and parts, from [`site/BRAND.md`](../site/BRAND.md) |
| `Ankita/Screens` | The screens |
| `Ankita/Text` | Every line, one file for each language, with the same keys in each. Lines that the website also has are the website's own. |
| `Ankita/Fonts` | Anek for six scripts and Noto Nastaliq Urdu (SIL Open Font License), cut to the weights the app uses |
| `Ankita/Assets.xcassets` | Made from the website's drawings by `tools/pictures.mjs`. Change the drawing in `site/src/art.mjs`, then run it again. |

## Why it is not the Android code

The Android screens are Compose with Android's own speech, storage and background work, in a look that Ankita is not going to use. What carries over is what matters
to the server: the endpoints, the checks (tested here with the same cases as `shared-model/`), the scheme states and the order of the first screen. Sharing the
screens would have meant rebuilding the Android app first and adding a large runtime to a download for people who pay by the megabyte.

## How it treats a worker's details

- The sign-in is in the Keychain, on this phone only. A deleted and re-installed app starts empty.
- The last answers from the server are kept so the app opens without signal, in files that iPhone locks with the phone and leaves out of backups. Signing out removes them.
- Aadhaar shows its last four digits and is never read aloud. Amounts show only when the server says that the NGO has checked them.
- A spoken question becomes text on the phone. Where the phone cannot do that for a language, there is no microphone button, instead of sending a voice to Apple.
- Nothing is logged, and there is no analytics or crash service.
