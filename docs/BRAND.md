# The Cathedral & the Vault

Symbiotic's visual identity borrows its grammar from three places: the 1968 caper film — split screens, checkerboard cuts, bold title cards, a bossa-nova pulse — the stained-glass chapel, where every pane carries a fixed meaning, and the bank's pneumatic tube desk, where a sealed message travels through a colored pipe and arrives at the right spot at the right time. The result is a visual language for a serious claim: **taking intelligence home is a rite, and it should feel like one.**

No copyrighted film assets, stills, scores or typefaces are used. The motifs are original; the fonts are open source and self-hosted.

## Palette

| Token | Hex | Use |
| --- | --- | --- |
| Ink | `#0b0e11` | Night ground for every reel and art card |
| Vellum | `#f2ead9` | Primary light type and ledger paper |
| Lapis | `#1f3f91` | The vault, architecture sections, deep glass |
| Lapis bright | `#2c56bd` | Lit glass in the pneumatic tubes |
| Vermilion | `#e24a2a` | The theft, the strike-through, the honest stamp |
| Vermilion deep | `#a83216` | Small vermilion text and stamps on vellum paper |
| Celadon | `#93b9a4` | Witnessed facts, receipts, quiet accents |
| Gilt | `#d2a84b` | Rules, frames, emphasis, the fourth tube |
| Rose | `#c55d6e` | Auxiliary glass tone, used sparingly |

Vermilion is reserved for what the cloud took and what has not been proven. Celadon marks evidence. Gilt marks the framework that holds both. On light paper surfaces, small vermilion text switches to **Vermilion deep** to keep contrast; the bright vermilion stays for display type, fills and ink-ground marks. The focus ring is surface-aware: celadon on the night ground, ink on paper, vellum on the title card.

## Typography

| Role | Face | Notes |
| --- | --- | --- |
| Title cards | **Anton** 400 | Uppercase, tight leading, the poster voice |
| Sacred & editorial display | **Cormorant Garamond** 400–600, roman and italic | Headlines, pull quotes, the creed |
| Body & interface | **Jost** 300–600 | Prose, labels, navigation |
| Technical labels & ledgers | **IBM Plex Mono** 400–500 | Reels, modules, stamps, terminal |

Every face is self-hosted in `docs/assets/fonts/` (SIL Open Font License, see `docs/assets/fonts/LICENSE.md`). The site makes no third-party runtime requests.

### Type scale

Nine steps, defined once as custom properties in `site.css` and used everywhere else:

| Token | Size | Role |
| --- | --- | --- |
| `--fs-xs` | 12px | Micro labels, captions, metadata, table headers, manifold station names, footer fine print — the 12px floor |
| `--fs-sm` | 13px | Navigation, buttons, eyebrows, chips, code, job and ticket body copy, table cells |
| `--fs-base` | 16px | Body copy, card roles, panel lists, checklist items |
| `--fs-md` | 18–21px | Hero subtitle, section asides, architecture lede, ledger aside |
| `--fs-lg` | 24–32px | Pull quotes, ticket titles, title-card billing, invitation lede |
| `--fs-xl` | 30–44px | Card, creed, panel, job and cast headings; pillar figures |
| `--fs-2xl` | 40–68px | Section display headlines and the theft quote |
| `--fs-hero` | 28–108px | The hero statement |
| `--fs-title` | 56–200px | Film title card and invitation title |

Code snippets, nested display italics and decorative glyphs use relative `em` sizing inside these steps; no selector declares an ad hoc root font size and no small label drops below 12px.

## Motifs

- **Seven pneumatic tubes.** Browse, Chat, Vision, Host, Web, AI, Receipt — colored glass pipes rising from a brass dispatch manifold. The pipes carry iconography only, with no captions above them; the brass rail at their base is the station index, naming the seven stops in mono between rivets (on phones the rail wraps and the rivets drop away). Each tube holds a brass carrier capsule with a paper label bearing a recognizable icon: a magnifier, a speech bubble, an image frame, a chip, a globe, a sparkle and a checked page. The fourth tube, Host, is tallest and gilt, and carries a lapis capsule for contrast.
- **Paper case files and a playbill.** The Theft's four evidence cards are cream case files — ink borders, a vermilion top rule, dot grain and deep-vermilion stamps — rather than colored app tiles. The Cast is a playbill billing block: two large lead cards over a two-column support sheet of compact credits, with lapis module labels and no hover lift on non-interactive cards.
- **Split screen.** Left: the title or claim. Right: the evidence (glass tubes, architecture, ledger). A single gilt hairline divides them.
- **Reels and numerals.** The site is seven reels; section markers use two digits in mono (`REEL 04 / 07`).
- **The hero cadence.** The overture is three equal lines — "In the beginning / was the Word. / Then the Word was rented." — followed by one plain sans subtitle: "In the beginning was IE. In the beginning was Chrome. Now the Word runs on Android, native runtimes and LLMs — one brain, on your phone and your Mac." Its footer is a single slug, "In seven reels · MMXXVI", opposite the scroll cue. No reel eyebrow, no dictionary block, no nested title layers. The title card that follows carries only the letter-spaced SYMBIOTIC title, three credits and one fine line — no eyebrow.
- **Receipts and stamps.** Evidence is set as a ledger or stamp (`WITNESSED IN CI`, `UNTESTED ON PHYSICAL PHONES`), never as a vague badge of quality.
- **Checkerboard and registration marks.** Corner ticks, thin frames and subtle grids supply the caper title-sequence geometry without copying any frame.

## Voice

Short declaratives with a liturgical cadence, then plain technical English. Open with necessity ("In the beginning was the Word. Then the Word was rented."), move immediately to the real architecture, and keep every claim inside the evidence in `docs/DEVICE_GATES.md` and `docs/ARCHITECTURE.md`.

Honesty is part of the aesthetic: the physical-phone gates are displayed as `untested` on the site, in the README and in the brand art. Never soften that into "supported".

## Motion and sound

- Staggered title reveals, rising tubes, slowly bobbing capsules, a slow glass sweep and a breathing halo on the overture.
- **Liquid glass headline.** On hover, each large hero line becomes a frosted glass plate: `backdrop-filter` blurs the tubes behind it while a bright ice-blue and gilt gradient sweeps across the letterforms inside the plate. Hover-only, fine-pointer only.
- Scroll reveals and active-reel tracking; architecture layers switch as accessible tabs with keyboard navigation.
- The score is an original bossa-nova cue synthesized in the browser with Web Audio (electric piano, upright bass, brushes, shaker and a small generated plate). Nothing is downloaded, and playback starts only on a click.
- `prefers-reduced-motion` removes animation and shows all content immediately.

## Accessibility and responsive rules

- Every interactive target is at least 44px on touch; header links, score button, menu controls, skip link, scroll cue and footer links all meet it.
- `:focus-visible` uses a 2px surface-aware ring (`--focus`): celadon on ink, ink on vellum, vellum on the title card.
- Microtype has a 12px floor (`--fs-xs`); larger text is dimmed no lower than the measured AA thresholds, with deep vermilion carrying small text on paper.
- The menu opens below **1240px**; CSS and JavaScript use the same cutoff, and the open menu closes when resized back above it.
- On phones (`≤680px`) the device-gate table keeps its table roles and semantics while stacking each row; both phone names are shown via `data-label` above each status, and the table never scrolls sideways. All seven gates stay `untested`.
- Copying the architecture JSON gives a visible label change and live-region announcement on both success and failure.
- Below 380px the header tightens its gaps, score padding and brand tracking so the brand, Score and Reels controls stay inside the page padding.

## Surfaces

| Surface | Files |
| --- | --- |
| GitHub Pages site | `docs/index.html`, `docs/assets/css/site.css`, `docs/assets/js/site.js` |
| Icons and favicon | `docs/assets/favicon.svg`, inline glyphs in `docs/index.html` |
| Social card (1200×630) | `docs/assets/og.png` |
| README banner (1600×680) | `docs/assets/readme-hero.png` |
| README architecture (1600×900) | `docs/assets/readme-architecture.png` |
| README badges | `docs/assets/badges/*.svg` |
| Fonts | `docs/assets/fonts/` |

The PNG art is composed from the same palette, fonts, hero cadence, tube-and-capsule markup, icon set and manifold station index as the site and rendered with headless Chrome at its final dimensions.

## Do and don't

**Do** keep the frame quiet and the type loud; keep every size on the nine-step scale; let vermilion appear only where something is struck or unproven; use deep vermilion for small text on paper; use mono for every number; pair an evocative headline with a factual paragraph; reserve the liquid-glass hover for the hero headline; let the tubes carry the color and iconography while the manifold rail names the stations and the copy carries the proof.

**Don't** introduce third-party runtime assets, gradients that muddy the glass, rounded "app" cards, stock startup illustration, ad hoc font sizes, or claims that outrun the device gates. Never stack an eyebrow, title, dictionary entry and subtitle on the hero again, never repeat the thesis paragraph in the next reel, never reintroduce tube captions or a title-card eyebrow, and never turn the evidence cards back into colored tiles. Keep the caper cool — the film is a heist, not a costume.
