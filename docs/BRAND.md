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
| Celadon | `#93b9a4` | Witnessed facts, receipts, quiet accents |
| Gilt | `#d2a84b` | Rules, frames, emphasis, the fourth tube |
| Rose | `#c55d6e` | Auxiliary glass tone, used sparingly |

Vermilion is reserved for what the cloud took and what has not been proven. Celadon marks evidence. Gilt marks the framework that holds both.

## Typography

| Role | Face | Notes |
| --- | --- | --- |
| Title cards | **Anton** 400 | Uppercase, tight leading, the poster voice |
| Sacred & editorial display | **Cormorant Garamond** 400–600, roman and italic | Headlines, pull quotes, the creed |
| Body & interface | **Jost** 300–600 | Prose, labels, navigation |
| Technical labels & ledgers | **IBM Plex Mono** 400–500 | Reels, modules, stamps, terminal |

Every face is self-hosted in `docs/assets/fonts/` (SIL Open Font License, see `docs/assets/fonts/LICENSE.md`). The site makes no third-party runtime requests.

## Motifs

- **Seven pneumatic tubes.** Voice, Memory, Image, Host, Mesh, Judgment, Receipt — colored glass pipes rising from a brass dispatch manifold (`PNEUMATIC MESH · ANY REQUEST · RIGHT POD · RIGHT TIME`). Each holds a brass carrier capsule with a paper label. The fourth tube, the Host, is tallest and gilt, and carries a lapis capsule for contrast.
- **Split screen.** Left: the title or claim. Right: the evidence (glass tubes, architecture, ledger). A single gilt hairline divides them.
- **Reels and Roman numerals.** The site is seven reels; the tubes are I–VII. Numbering is always two digits in mono (`REEL 04 / 07`).
- **The dictionary entry.** The hero subtitle is set as a definition: a mono `SYMBIOTIC, ADJ.` term, the serif definition, and an italic turn that lands on Android, native runtimes and LLMs sharing one device.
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

The PNG art is composed from the same palette, fonts, tube-and-capsule markup and definition subtitle as the site and rendered with headless Chrome at its final dimensions.

## Do and don't

**Do** keep the frame quiet and the type loud; let vermilion appear only where something is struck or unproven; use mono for every number; pair an evocative headline with a factual paragraph; reserve the liquid-glass hover for the hero headline; let the tubes carry the color and the copy carry the proof.

**Don't** introduce third-party runtime assets, gradients that muddy the glass, rounded "app" cards, stock startup illustration, or claims that outrun the device gates. Keep the caper cool — the film is a heist, not a costume.
