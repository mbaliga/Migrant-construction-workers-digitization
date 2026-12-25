# The NGO's records: loading them and who sees what

The NGO keeps one Excel workbook: a tab for each district, a line for each worker at a camp, and what became of the labour card.
The importer reads it on the server itself. **The workbook and its lines never go into this repository, a build, a test or a log.**
Everything here is tested with `SampleSheet.kt`, a made-up workbook in the same layout.

## Before real records go in

The importer refuses, and says which of these is missing, unless all are true:

1. The server runs the profile `prod` alone. The beta server cannot take real records at all.
2. Codes really arrive by SMS (a real `OtpSender`), and no shared tester code or password sign-in is on.
3. Somebody at the NGO has agreed to it. Their name goes on the command line and into the audit log.

Then, on the server:

```sh
sudo ankita import workbook.xlsx --privacy-approved-by "Full name"
rm workbook.xlsx
```

It prints counts, and writes a list such as `HYD!120,mobile.unusable` (tab, line, what is wrong) into `/opt/ankita/imports`. Neither says who anybody is.
Run it again with a newer copy at any time: unchanged people are left alone, and what staff typed in since is not overwritten, the number of the card
included. Somebody enrolled in the Field app is found by that number too. A mobile or a receipt that is new or changed does not make a second person: the
same name, village and camp are enough when nobody else in the copy fits. Where they are not, the line is added and the report says `maybe_here_already`.
`line_not_loaded` is a line that could not be stored; the others were. `maybe_removed_earlier` is a line left out because somebody with that name, village and camp was erased or is hidden: if it is another person, enrol them with a form.
`added_but_name_was_removed` is a line that was added although somebody of the same name in that district was erased, because the line says too little to tell: ask, and
delete it again if it is them. `added_but_mobile_was_removed` and `added_but_card_was_removed` say the same about a mobile or a card number under another name: a family shares phones, or it is that person with the
name written differently. `removed_earlier` is a line left out because that very person was erased or is hidden; with a record they have now, the line goes there. A card number alone is a guess, so the
report then says `maybe_removed_earlier`. With `removed_but_similar_in_use` somebody of nearly that name uses the same mobile: if it is the same person, write
their card down on that record. All of this also holds for somebody who was enrolled in the app and never was on the list. `mobile.now_shared` means that a mobile somebody here had alone is shared from
now on: look them up, because without a PIN and a card number they need a sign-in code from staff.

## What it does with a line

| Part of the line | What happens |
|---|---|
| Columns | Found by their headings, so a moved column does not shift data. The kiosk code (MeeSeva ID) and remarks are not loaded. |
| Dates | Read in every way the sheet has them. One before 2023 or in the future is a typing error: the camp stays, without a date. |
| Blank "card delivered" | `unknown`, never "no". |
| Same person twice | Joined on card number, or on name with mobile or receipt, **only when the names agree**. Joining two people would show one of them the other's record. |
| Same card number, different names | Nobody keeps it as a way in, and both are marked `registration_clash` for the office. If staff read the number off somebody's card here, that person keeps it, only the new line is marked, and the report says `registration.kept_by_staff`. |
| A card number that does not fit the board's pattern | Marked `registration_odd`. It still opens the record with the PIN, unless two people have it. It never joins two lines. |
| Similar names on one mobile | Left apart and marked `maybe_twice`: a brother looks like this too. |
| Names, mobiles, villages, card and receipt numbers | Encrypted under each worker's own key, with keyed hashes for searching. Erasing a worker destroys the key, and the hashes of everything the list ever said about them stop the next import from bringing them back. |
| Field techs' phones | Not filled with imported people. A tech looks one person up, and that look is logged. |

## Who sees what

A worker: their own record. A field tech: one worker at a time, in their own region, by exact search. A district coordinator: their districts, shortened
until they give a reason. State and head office: their regions or all, the same way. Row-level security in Postgres picks the rows, so a mistake in a
screen cannot show more. Every look at a record is in the audit log, with the reason. The calls are in [SIGN_IN.md](SIGN_IN.md).
