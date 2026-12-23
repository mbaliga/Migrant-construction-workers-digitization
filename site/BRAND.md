# How Ankita looks and speaks

The colours, mark and type were approved on 22 December 2026. On 23 December the pictures were rebuilt around tools and things, as big solid shapes.
If the NGO has a logo of its own, it comes first and this follows it. The apps should use the same colours, type and pictures.

## The mark

The A of Ankita is a stepladder: the thing a worker stands on to reach further. The top step is marigold.
On marigold the top step is white. Leave space around it as wide as one leg. Never tilt it, outline it or put it in a circle.
The name is always written in the letters of the page it is on: Ankita, అంకిత, अंकिता, انکیتا, ଅଙ୍କିତା, ಅಂಕಿತಾ, அங்கிதா.

## Colour

| Name | Value | Where |
|---|---|---|
| Peacock | `#0b5563` | The mark, buttons, links |
| Deep | `#06343e` | The ground: top strip, footer |
| Marigold | `#ffb71b` | Money, the treads of steps, the main thing in many pictures |
| Brick | `#c4432a` | Accidents, warnings, the Listen button. Nothing else. |
| Mist | `#e4f0ef` | Quiet bands and tiles |
| Ink | `#12272c` | Words |
| Sky | `#9fd8ea` | The first screen, and a picture ground |
| Deep blue | `#2159cf` | Picture ground only |
| Leaf | `#1c7c53` | Picture ground, and "done" inside pictures |
| Pink | `#f9a6bd` | Picture ground only |
| Cream | `#fff6df` | Picture ground, paper and enamel inside pictures |

White or ink words on peacock, deep and brick; ink words on marigold and mist. One look, for bright sun and cheap screens: no dark version.

## Type

Anek, by Ek Type, for English, Hindi, Bhojpuri, Telugu, Kannada, Tamil and Odia. It is one family drawn for Indian scripts, so every
language looks equally at home. Noto Nastaliq Urdu for Urdu, with twice the line height. Words never go below 15 px, and body text is 19 px on a phone.
Digits are always 0 to 9, because that is how fees and phone numbers are printed.

## Pictures

- **Pictures show tools and things, never people.** No faces, hands, arms or legs. A helmet, a turban, a pair of sandals or a shawl stands in for
  the person: three pairs of sandals are a family, a cradle is a birth, a turban and a garland are a wedding.
- **Everything is a big solid shape:** a flat lit face, a darker side below and to the right, and one hard shadow falling the same way. A little print grain.
  No outlines, no soft shading, no gradients except the floor of the big home picture.
- **One bold thing fills the square.** It must stand at least 4 to 1 against its ground; the build stops if it does not. Check it in grey and at 64 pixels.
- **Grounds change from picture to picture.** Peacock and marigold are the anchors; sky, deep blue, leaf, pink, cream and brick go between them.
  Two pictures next to each other in a group never share a ground.
- **The alert strip** ("Stay safe from cheats") is the one place three colours meet edge to edge: marigold, brick and sky, a whole section for each warning. The joins slant, top to the right, and mirror for Urdu; on a phone the sections stack as bands with slanted joins. Each picture stands straight on its section with no square, in a drawing made for that colour (`ALERT` in `art/pictures.mjs`; the build stops if one is too faint). Words are ink on marigold and sky, white on brick. No other section gets this treatment, so it keeps meaning "careful".
- **Squares are for tiles only:** a picture that is a tile of its own in a grid or a list, like the benefits, the papers and "What do you need?".
  Everywhere else it stands straight on the page with no ground: page headers, section headers, steps, figures, notices and buttons.
  It keeps its sides and a pale shadow. White or marigold things would fade on a pale page, so there they turn peacock, brick or leaf (`CLEAR` in `art/pictures.mjs`).
  The build stops if the main thing is too faint on mist, or the ambulance on brick.
- The photo on a card is always the plain profile icon.
- Sad things stand on peacock, deep or sky, with nothing playful near them.
- Use things people here know from work and home: the pan and spade, the trowel, the checked towel, the lamp, the glass bangles.
- Illness, injury and death are shown quietly: an empty bed, crutches, a lit lamp. Nobody is shown hurt, begging or helpless.
- One picture for one meaning, used the same way everywhere. They are all in `art/pictures.mjs`.
- Every step, paper and choice has a picture, so that someone who cannot read can still find the way.
- Steps climb: each one stands on a marigold tread, and on a wide screen each tread is higher than the last.
- No photographs of workers unless the NGO took them and the people in them agreed.

## Numbers

- A big figure is peacock and stands on a marigold tread, with a picture above it and plain words below. It is rounded down and ends in a plus.
- It may count up once when it is first seen. The final figure is in the page from the start, for people without JavaScript or who ask for less motion.
- Charts use one colour, peacock. A second part is told apart by thin lines, never by a second colour.
- Every chart has its figures as a table too, and says in a line what it leaves out.

## Voice

- Say one thing in a line. Under ten words where possible. Speak to "you".
- Use the word people say at the work site ("labour card", "SMS", "renew"), written in their own letters.
- Say what is not ready. Never promise money: the board decides.
- Always clear that Ankita is an NGO's service and not a government office. No emblems, no official-looking seals.
- No amounts, dates or phone numbers that have not been checked at the source.
