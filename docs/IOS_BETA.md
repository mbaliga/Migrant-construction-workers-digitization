# The iPhone beta

The Ankita worker app for iPhone lives in [`ios/`](../ios). A build runs on made-up people inside the phone until the beta server exists, so a
trial can start before anything is hosted. Every screen says "Trial app. Do not type anyone's real details."

Nobody needs a Mac. GitHub's Macs build the app, open it on a simulated iPhone, and send it to TestFlight when somebody starts that by hand.

## What a tester does

Installs Apple's TestFlight app, accepts the invitation, opens Ankita, picks a language, then presses "Testers: fill in the sample number",
**Send the code**, "Testers: fill in the sample code", **Next**.

Sample numbers are 6000000000 to 6000000019, the code is 123456 and the PIN is 2580. Numbers that end in 1, 5 or 9 have a card that must be renewed.
Numbers that end in 3 or 7 have a new card that the board has not approved. The rest have a card in order. Any other number is refused.
The number 6000009001 is a made-up phone that a whole family uses: after the code, the card ends in 1201 or 1202. For a worker without a phone, press
"I have a code from Ankita's staff", type K7M2Q-9XH4P, and after that sign in with card number SAMPLE/HYD/0000 and the PIN.
For 6000000002 our staff have already asked to delete the record, so the app asks that worker first of all. Everybody else finds it under My card, My
permissions. Nothing is deleted in a trial. 6000009100 is a number of staff: it has no worker's card.

## TestFlight, in order

Steps 1 to 5 belong to the person who holds the Apple account. They include agreements and a payment, so nobody else can do them.

1. **Decide whose account it is.** The NGO's own account shows the NGO's name to everyone who installs the app, and it is the long-term home. Apple asks
   an organisation for a D-U-N-S number, a working website on its own domain, an email address on that domain, and somebody who may sign for it. A personal
   account is quicker and shows the person's own name. Moving the app to another account later is possible, but it is one more job.
2. **Join the Apple Developer Program:** 99 USD a year, or free if Apple approves a waiver, which a recognised nonprofit can ask for while it enrols. In India
   enrolment is only open inside the **Apple Developer** app. Apple's page: <https://developer.apple.com/support/enrollment/>
3. **Agree on the app's permanent name in the store**, `support.ankita.worker` (the same as on Android). The first upload fixes it for good. To change it before
   then, change `ANKITA_APP_ID` in `ios/Config/Base.xcconfig`.
4. **Register the app.**
   1. On developer.apple.com, **Certificates, Identifiers & Profiles → Identifiers → +**, App IDs, App, **Explicit**, and that name. No capabilities need a tick.
   2. In App Store Connect, **Apps → + → New App**: iOS, the name Ankita, the main language, the same bundle ID, and any SKU, such as `ankita-worker`.
      If the name Ankita is taken, add a few words, such as "Ankita: labour card help".
5. **Make a key for the uploads.** App Store Connect, **Users and Access → Integrations → Team Keys**, access **Admin**. Apple only lets an Admin key sign a
   store build this way. Download the `.p8` file and keep it in a password manager. Never put it in this repository, which is public.
   In GitHub, **Settings → Secrets and variables → Actions**, add four secrets:

   | Secret | What goes in |
   |---|---|
   | `APPLE_API_KEY_P8` | everything inside the `.p8` file, with its first and last lines |
   | `APPLE_API_KEY_ID` | the key's ID, from the same page |
   | `APPLE_API_ISSUER_ID` | the Issuer ID above the list of keys |
   | `APPLE_TEAM_ID` | the ten-character Team ID, under Membership details on developer.apple.com |

6. **Send a build.** GitHub, **Actions → iPhone → Run workflow**, tick "Send this build to TestFlight". It tests first and uploads only if every test passes.
   (The Run workflow button appears once this workflow is on the default branch.)
7. **Answer the encryption question** that App Store Connect shows beside the build. This is the account holder's own statement to Apple. For the answer: the app
   talks to its server over ordinary HTTPS, keeps the sign-in in the iPhone's Keychain, and contains no encryption of its own.
8. **Invite testers.** App Store Connect, **Apps → Ankita → TestFlight**. *Internal* testers are up to 100 people added under Users and Access, and they can start
   without a review. *External* testers are up to 10,000 people by email or a public link, and Apple reviews the first build first. In the review notes, say that the app
   runs on made-up people and give the sample number, code and PIN above.

A build works for 90 days, then testers need a newer one.

## When the beta server is up

Set `ANKITA_SERVER = api.ankita.support` in `ios/Config/Base.xcconfig` and send a new build. Testers then sign in with the server's own sample numbers and code
(`sudo ankita testers`, [BETA_DEPLOY.md](BETA_DEPLOY.md)), and the two "Testers:" shortcuts disappear by themselves. Before that build goes out:

- Fill in `NSPrivacyCollectedDataTypes` in `ios/Ankita/PrivacyInfo.xcprivacy` and Apple's privacy questions to match what the server then holds (name, phone number, address,
  bank account, Aadhaar's last four digits, family). A sample build sends nothing, so both are empty now.
- Try it against that server. The app's requests are tested against the API's documented shapes, not against a running server.

## Before real workers use it

Everything in [BETA_DEPLOY.md](BETA_DEPLOY.md) section 5 applies, and for this app also:

| Gap today | What closes it |
|---|---|
| The seven translations are machine drafts, marked "still checking" in the app | A native speaker reads every line in `ios/Ankita/Text`; then `isReviewed` in `Core/Words.swift` |
| No NGO phone number, WhatsApp or complaint officer | Fill in `Contacts` in `ios/Ankita/App/AppModel.swift` |
| Tried only on a simulated iPhone, on the newest iOS | A real iPhone, and an old one with iOS 16, held by somebody in the sun |
| The voices, the microphone and the phone buttons cannot be tried on a simulated iPhone | The same real iPhone, in each language |
| No Odia voice on iPhone, so there is no Listen button in Odia | Recordings, as for the website |

The field team's app is Android only.
