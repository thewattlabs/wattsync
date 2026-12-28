# DESIGN.md

How wattsync looks, and the patterns its screens are built from.

This is the fifth document in the set: [README.md](README.md) for what the app does, [SPECS.md](SPECS.md) for how it
is built and what it guarantees, [CONTRIBUTING.md](CONTRIBUTING.md) for the process, [AGENTS.md](AGENTS.md) for the
invariants. This one is the visual and interaction system. It is not a mock-up and not a mood board — it is the set of
decisions that a screen must not make up for itself.

**Status: adopted.** Every slice in §8 has landed and its row says what the code does; the pull request that landed a
slice moved its row, and [SPECS.md](SPECS.md) §15 describes the same behaviour in prose. Where this document and the code
disagree, the code is what users see, and the row is the honest statement of the gap.

## 1. What this document decides

It decides four things, and refuses to decide a fifth:

1. **Colour and type** — the values, their light and dark counterparts, and which combinations are allowed (§3).
2. **Shape and space** — the two surface shapes, the radii, the grid, when a shadow is allowed (§3.4).
3. **Patterns** — how a list is shaped, how state is announced, how detail is hidden and revealed, where the primary
   action sits, how a form validates (§4).
4. **Screens** — the layout each of them is composed from (§5).

It does **not** decide behaviour. What a run does, what a delete means, what the app will refuse: those are
[SPECS.md](SPECS.md)'s, and a design change that quietly alters them is a defect.

## 2. Principles

1. **One number per card.** A pair answers "is it healthy, and when did it last run" before anything else.
2. **State before detail.** Status is a pill in the header, never a sentence in the middle of a paragraph.
3. **Progressive disclosure.** Anything a user needs once a month is behind a disclosure, and the default view stays
   short.
4. **One primary action per surface.** Filled button. Everything else is a link, an icon, or inside `⋯`.
5. **Colour means meaning.** Accent is interactive or healthy; the band is the brand; neither is decoration.
6. **No developer shorthand reaches a screen.** No `content://` URIs, no enum names, no `ms`, no unformatted bytes.
7. **Calm on mobile.** Hairlines and white fills for things at rest; the soft shadow only for things that float.

## 3. Foundations

### 3.1 Colour

The palette is fixed. It is slate and blue, it has light and dark values with contrast ratios chosen rather than
measured afterwards, and it does not change with the wallpaper.

| Token | Light | Dark | Meaning |
| --- | --- | --- | --- |
| `bg` | `#f8fafc` | `#0b1220` | The scaffold behind everything |
| `surface` | `#eff6ff` | `#141d33` | A tinted group behind related cards; selected rows; the track of a segmented control |
| `card` | `#ffffff` | `#121b30` | Every card, sheet and dialog |
| `fg` | `#0f172a` | `#e2e8f0` | Titles and body |
| `muted` | `#64748b` | `#94a3b8` | Metadata only — never body text at length |
| `line` | `#e2e8f0` | `#223052` | Hairline dividers and card borders |
| `accent` | `#2563eb` | `#2563eb` | Fills, buttons, progress, focus rings, status dots |
| `accentText` | `#1d4ed8` | `#60a5fa` | Accent **text**: links, chip labels, small labels |
| `codeBg` | `#eef2f7` | `#141d33` | Monospace chips: digests, remote paths, version |
| `band` | stepped gradient | same | The brand rule (§3.2) |

Contrast, as designed: `muted` 4.5:1, `accent` 4.9:1 and `accentText` 6.4:1 on `bg` in light; `muted` 7.3:1 and
`accentText` 7.4:1 in dark. Two rules follow from those numbers and are not negotiable:

- **`accent` never sets text.** It is 4.9:1 in light, which is thin for small type, and 3.7:1 against `bg` in dark,
  which fails. Text that must look accent-coloured uses `accentText`.
- **Dark mode elevates by darkness, not by shadow.** `card` (`#121b30`) is darker than `surface` (`#141d33`); the
  separation is carried by `line` plus the darkness. A shadow that is invisible on near-black is not an elevation cue.

The palette deliberately carries no semantic colours, so three are added and nothing else:

| Meaning | Light | Dark |
| --- | --- | --- |
| Succeeded, healthy | `accentText` on `surface` | `accentText` on `surface` |
| Partial, conflict, warning | `#92400e` on `#fef3c7` | `#fcd34d` on `#3a2a0a` |
| Failed, destructive | `#b91c1c` on `#fef2f2` | `#fca5a5` on `#3a1212` |

Success is quiet on purpose: it is the normal case and does not get a celebratory colour. `Running` is not a colour at
all — it is the band, moving.

**On dynamic colour.** Material You is switched off when this palette lands. The contrast pairs above, the stepped band
and the light/dark inversion are the identity; a palette sampled from a wallpaper would be a different app on every
phone, and the ratios this document promises would stop being true.

### 3.2 The band

One stepped gradient, four hard stops, used once per screen at most:

`linear-gradient(90deg, #1e3a8a 0 25%, #2563eb 25% 50%, #38bdf8 50% 75%, #e0f2fe 75% 100%)`

- **Running**: a 2 dp band along the running card's top edge, the only animation in the app.
- **About**: a 4 dp band under the app name — the one piece of brand on that screen.
- **Nowhere else.**

The hard stops are the point. Do not smooth it into a gradient, do not tint it, do not rotate it, do not put text on
it.

### 3.3 Type

One sans for everything a person reads, one mono for machine values. Five steps; a sixth size is a defect.

| Step | Size / weight | Used for |
| --- | --- | --- |
| Display | 32 / 700, −0.5 tracking | The screen title, once per screen |
| Title | 20 / 600 | Card headers, section headers, sheet titles |
| Body | 15 / 400, 22 line height | Prose, form values, explanations, empty states |
| Meta | 13 / 500, `muted` | Timestamps, counts, one-line summaries, helper text |
| Mono | 12.5 / 400, on `codeBg` | Digests, remote paths, the version string |

Monospace is a signal, not decoration: it appears only where the value is something a machine produced and a person
might copy. A short digest is two mono chips side by side, not a paragraph of wrapped hex.

### 3.4 Space, radius, elevation

- **Grid**: 4 pt. Gutters 20 dp (32 dp at ≥600 dp width). Card padding 16, card gap 12, section gap 24, list row 56,
  card header 20.
- **Content width**: capped at 640 dp and centred. This is the phone-sized reading of a `72rem` measure; a phone at
  20 dp gutters never reaches it, a tablet does.
- **Radius**: cards, sheets and dialogs 12; buttons and inputs 8; chips and pills fully rounded; mono chips 6. Three
  shapes plus a pill, and nothing else.
- **Elevation**: a card at rest is `card` on `bg` with a 1 dp `line` border and **no shadow**. The soft three-layer
  shadow (`0 1px 2px rgba(37,99,235,.06), 0 4px 12px rgba(37,99,235,.08), 0 12px 32px rgba(15,23,42,.06)`) belongs to
  overlays only: a bottom sheet, a dialog, a snackbar, the FAB where one survives. Dark mode gives overlays a `line`
  border and a deeper shadow.

### 3.5 Motion

One duration, one curve: **150 ms**, decelerate in, standard out. No springs, no bounce, no staggered entrance. Tab
switches cross-fade; sheets slide up from the bottom; a disclosure chevron rotates; the band advances only when a real
count advances. A one-second skeleton may cover a first load; after that, a screen that is refreshing shows its existing
content.

## 4. Patterns

### 4.1 Navigation

Three destinations, not five:

| Destination | Holds |
| --- | --- |
| **Sync** | The pairs, and the way into one |
| **Activity** | Runs and file history, as two segments of one surface |
| **Settings** | Presets, the debug log, About, the version |

The reasoning: `Log` and `Activity` were two views of the same history, and `Files` is not a peer of the pairs — it is
one pair's contents, reached from that pair. Removing two peers from the tab bar is what lets the remaining three be
legible.

- The pair editor and a pair's detail are full-screen pushes, not tabs, and both back out to Sync.
- Settings is a list of rows, not a row of chips above changing content.
- Add-pair lives in Sync's top bar as `+`. There is no FAB: it overlapped the second card and its job is one tap.
- Tab, detail and settings-subpage state are `rememberSaveable`, so rotation keeps them.

### 4.2 Two surface shapes

- **Row** (56 dp): name, status or value, one meta line, chevron. Bare, separated by `line`, on `bg`. For homogeneous
  lists — runs, log entries, settings.
- **Card** (radius 12, `card`, 1 dp `line`): for something that holds state or actions — a pair, a status summary, a
  form section.

Mixing them is what makes a screen feel flat: when everything is a card, nothing is. A list of runs is rows; the pair
they belong to is a card.

### 4.3 Status language

One pill, five fixed phrases, always in the header at the top right:

`Succeeded` · `Partly succeeded` · `Failed` · `Running` · `Paused` · `Never run`

`Never run` is `muted`, not a status colour. The pill always carries its word: the dot or the tint is a second channel,
never the only one.

### 4.4 Disclosure

One pattern, one label per state: `Show details` / `Hide details`, chevron rotating 150 ms. Behind it: digests, the
policies, vault flags, save-credentials. Collapsed by default, and remembered for the session only — a disclosure that
persists across launches is a second place for a setting to live.

### 4.5 Destructive actions

`Remove` and `Clear history` live in `⋯`, never in the action row. Both open a confirmation sheet whose first sentence
names the pair and whose second says what is lost, using the same words `SPECS.md` §15 uses for the pair lifecycle. No
"Are you sure?".

### 4.6 Forms

- Labels sit **above** the field. Never floating, never a placeholder doing a label's job.
- **Nothing is invalid before the user has touched it.** Errors appear on blur, or on submit for fields never focused —
  never on open. A form that greets a new pair with three red lines is the worst moment in the current UI.
- One error per field, under the field, in the danger tone, with the field border in the same tone.
- The endpoint type picker is a grid of six labelled options on `surface`; the chosen one is filled with `accent`.
- `Advanced` — conflict policy, deletion policy, the mass-deletion switch, vault flags — is one collapsed section, off by
  default.
- A sticky bottom bar holds `Save`. It is disabled until the form is valid, and says why on press when a field is
  missing.

### 4.7 States

Every screen and every card has four, and they are designed, not defaulted:

- **Empty**: one sentence and one action, centred, no card, no illustration.
- **Loading**: skeleton rows once on first load; afterwards, existing content stays put.
- **Running**: band, honest counts, cancellable, survives navigation away and back.
- **Error**: in the card that owns the failure, with the retry beside it. A snackbar alone is not an error report; it
  disappears before it is read.

## 5. Screens

### Sync

```
Sync                                              +
┌───────────────────────────────────────────────────┐
│ Documents                            ⬤ Succeeded │
│ This device · Documents → WebDAV                  │
│ Every 60 min · 12 min ago                         │
└───────────────────────────────────────────────────┘
```

A collapsed pair card, about 92 dp: name and status pill, then at most two meta lines — where it syncs, and when it
last did. No actions on the card. Tap opens the pair. A local folder reads `This device · Documents`; the tree URI is
never shown.

### Pair detail

Header: name, status pill, one line saying what the pair does. Then a summary block on `surface` — the last run's four
counts on one meta line, the schedule, the next run. `Run now` is a full-width filled button at the bottom, inside thumb
reach; while running it becomes `Cancel`, the band runs along the card's top edge, and the counts are honest (`3 copied,
1 failed`) with no percentage. A check reuses the same row and the same band but says what a check does: the button
reads `Stop check`, the counts read `1 204 files checked, 3 differ`, and the pill says `Checking` — a pass reads files
and writes nothing, so it must not look like a transfer that is doing nothing.

Under the counts is one line naming the file in flight — `holiday/2024-07.mkv · 3.1 GiB` — set before the file is read,
not after it lands, because the interesting wait is the one on a single large file. When the run is streaming that file
it also knows how far it has got, and the line says so (`1.2 GiB of 3.1 GiB`) while the band shows that fraction rather
than its sweep. A transport that moves whole files has nothing to say about the middle, and keeps the sweep.

A run `WorkManager` started looks the same, except the button holds the status word instead of an action: `Running` or
`Checking`, disabled. Only the app's own job can be cancelled, and a button that offered otherwise would lie. `⋯` holds Edit, Pause, Browse files, Verify…, Clear history, Remove. `Verify…` opens the depth sheet described below: one row
per depth the pair can honour, each with what it reads and the bytes it will read, the unavailable ones disabled with
their reason rather than hidden. `Run now` stays the only filled button on the screen.

### Editor

A single column of sections — Name, Source, Target, Schedule, Advanced — with the sticky `Save` bar. Each endpoint
section is a type grid, then the fields that type needs, then `Test connection`. The section header is the only heading,
so `Target` is never printed twice.

`Advanced` holds what a pair needs once a month (§4.4, §4.6): direction, conflict and deletion policy, the vault flags,
the saved-credential switch and `Check integrity: Never / Weekly / Monthly`. The check period is a choice inside the
schedule rather than beside it — a check runs under the schedule's network and charging rules — so a pair with no
schedule shows one muted sentence saying what to turn on, never a period that would never fire.

### Files

Reached from a pair, so the pair is implied. A breadcrumb bar on `surface`, rows with a leading type glyph, search in
the top bar, and an empty state that names the folder and offers the one action that ends it. Read-only, as `SPECS.md`
§15 requires.

### Activity

```
Activity
Last 100 runs    ·    42.2 MiB    ·    1 failed
Runs | Files
──────────────────────────────────────────────────
⬤ Photos        3 min ago    27 copied   2 conflicts
⬤ Documents    12 min ago     9 copied
```

Three stat tiles become one strip: numbers at 28/700, labels in `muted`, and only the failure count carries colour. Runs
are rows with a status dot on a hairline rail; a check's row counts what a check knows (`1 204 files checked, 3
differ`), and its sheet drops `Scanned` and `in/out` for `Checked`, `Differ` and, when it applies, `Could not check`. The `Files` segment is the old log: one line per entry — time, direction
glyph, path middle-ellipsized, size, dot — expanding in place for the error and the digests. It grows as a run writes,
entry by entry, because each row is handed over as it is persisted rather than read back on a timer. Filtering by pair is a
control in the top bar, not a row of chips; `All pairs` is the default.

### Settings, and About

Settings is rows: `Presets`, `Debug log`, `About`, then `Version` as meta. About is its own screen: the band under the
app name, then version, licence, third-party notices. A build whose notices are missing shows a warning banner on
`surface`, not three lines of red prose in the middle of a legal page.

## 6. Words

The screens already route every string through a resource, so the wording rules are enforceable:

- Sentence case everywhere, no terminal full stops in titles or labels, no exclamation marks.
- A control is named for what it does (`Run now`, `Clear history`), not for what it is (`Submit`, `OK`).
- Counts read as counts: `9 copied, 119 skipped`, never `9/128` and never a percentage the engine cannot know.
- Failures say what happened and what it means for the user, in the backend's own words when it has them, and never a
  stack trace or an exception class.
- No enum names, no `ms`, no `MiB` without a formatted value, no developer abbreviations.

## 7. Accessibility

The contrast pairs in §3.1 already clear AA at the sizes they are used. On top of that:

- Rows and cards grow with the font scale: usable at 200 % text, unbroken at 250 %, nothing clipped and no fixed
  heights on text containers.
- Touch targets at least 48 dp, `⋯` and disclosure chevrons included.
- Status is never colour alone: the pill carries a word, and a dot is always accompanied by its label.
- The band is decoration and never the only carrier of meaning; progress is also a number.
- Every icon has a `contentDescription`; every toggle row is `toggleable` so the label is the target and the state is
  announced.

## 8. Adoption

What the code does, as of this document:

| Slice | State |
| --- | --- |
| The token set as the theme (§3) | Adopted: `Theme.kt` is the palette, the five type steps, three shapes and the 150 ms duration, and dynamic colour is off |
| The shared components (§4.2–§4.4) | Adopted: `StatusPill`, `RowSurface`, `CardSurface`, `Disclosure`, `MonoChip`, `BandProgress`, `EmptyState`, `WarningBanner` |
| Three destinations (§4.1) | Adopted: `Sync`, `Activity`, `Settings`, with pair detail, files and the editor as full-screen pushes |
| Sync as state-first cards (§5) | Adopted: 92 dp, a pill in the header, two meta lines and no actions |
| A pair detail screen (§5) | Adopted: one filled `Run now` / `Cancel`, the rest behind `⋯` |
| The editor's validation and sections (§4.6) | Adopted: labels above fields, errors on blur, an `Advanced` disclosure, a sticky `Save` |
| Activity with the log folded in (§5) | Adopted: one stat strip, then `Runs` and `Files` as two segments |
| Settings as a list, About as a screen (§5) | Adopted: three rows and three screens; the band is on About |
| Dynamic type and contrast (§7) | Adopted: no fixed height on a text container, 48 dp targets, every status carries its word, and `ThemeContrastTest` pins the ratios |
| The depth sheet (§5, Pair detail) | Adopted: `VerifySheet` lists the depths the pair can honour with their cost, and the choice is remembered per pair |
| A scheduled check (§5, Editor) | Adopted: `Check integrity: Never / Weekly / Monthly` in `Advanced`, shown only where a schedule can carry it, with the same option grid as the other choices |
| A check's own progress (§5, Pair detail and Activity) | Adopted: `RunProgress.mode` carries the run's kind, `CountText.kt` chooses the line for both the live counters and the finished run, the pill says `Checking` and the button `Stop check` |
| A run's live state, whoever started it (§5, Pair detail and Activity) | Adopted: `RunActivity` holds the active runs, their counters and the file in flight, keyed by pair; the log grows entry by entry; a scheduled run shows itself, and its button carries the status word instead of `Cancel` |
| Streamed transfers (§5, the band while a file is in flight) | Adopted: `Transfer.digestOf` and `copyInto` move a file through 64 KiB buffers, `RunProgress.fileFraction` makes the band determinate for the file in flight, and `:core:heapCeilingTest` copies and fully checks 512 MiB in a 256 MiB heap |
| Motion (§3.5) | Adopted: `Motion` holds the duration and the two curves, and the platform's reduced-motion setting collapses them |

The table is the contract: a slice is done when its row says so, and the row is updated by the pull request that lands
it, in the same change as the code.

## 9. What not to build

- No second accent, no gradient other than the band, no per-category tinted cards.
- No icon-only destructive action. A trash icon next to a history icon is not a labelled control.
- No percentage progress bars: the engine discovers its work as it goes and has no honest total.
- No badge counters on the tab bar.
- No new type size, no third radius, no shadow on a surface at rest.
- No creative reinterpretation of the band. Its four hard stops are the identity.
