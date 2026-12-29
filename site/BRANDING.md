# HawkNet site branding record

The site has two themes: the launch theme at `/hawk-net/` and `/hawk-net/simulator/`, and the Starlight documentation everywhere else. Both follow the Red Hawk Robotics (FRC Team 2713) brand guidelines from `FRC2713/hawk-brand`.

## Documentation theme

- **Consumed `hawk-brand` revision:** `5e7e99ed61cb263f0626428bae1e26e73598a6c0`
- **Vendored fonts:** `Barlow` (400, 600, 700, 700 italic), `Barlow Condensed` (700 italic), `Open Sans` (400, 600), and `Roboto Mono` (400, 700) in `src/assets/fonts/` with their original license files.
- **Vendored logos:** Unmodified `wing-single-red.svg`, `wing-single-white.svg`, `lockup-red.svg`, and `lockup-white.svg` in `src/assets/brand/` (plus `public/favicon.svg`).
- **Color tokens:** Exact palette values from `brand/tokens.json` (`#BA0C2F` True Red, `#333333` Charcoal, `#000000` Black, `#A3A19E` Cool Grey 7, `#F2F2F2` Light Grey, `#FFFFFF` White, `#5FC7BA` Light Teal).

### Starlight adaptations

- **Dark theme surfaces and contrast:** Starlight provides both light and dark modes. Dark mode uses Charcoal (`#333333`) and deeper neutral charcoal shades (`#1A1A1A`, `#222222`) for code/chrome contrast, with Light Teal (`#5FC7BA`) for dark-mode links and active states and True Red (`#BA0C2F`) for primary buttons and section rails.
- **Heading casing:** Major display titles (`h1`) use Barlow Bold / Barlow Condensed Bold Italic as specified in `brand/updates.md` (December 7, 2026). Body headings (`h2`, `h3`) use Barlow SemiBold/Bold in sentence case for long-form technical documentation readability while preserving the brand typeface hierarchy.
- **Monospace code blocks:** Expressive Code blocks use `Roboto Mono` alongside numeric tables (right-aligned with `font-variant-numeric: tabular-nums`).

## Launch page

Source: `src/pages/index.astro`, `src/styles/launch.css`, `src/components/launch/`, and `src/scripts/launch/`. All wording is in `src/data/launch-copy.ts`.

- **Consumed `hawk-brand` revision:** `061b98ba844921144615f07d31a7a64db8efb2e8`
- **Logos:** Unmodified `2713-white.svg` and `lockup-white.svg`.
- **Color:** True Red leads. Clear Sky (`#35B7EA`) marks open items and received reports, and is never text on white or a background for white text. Tone Red (`#C91F43`) is texture only.
- **Type:** Barlow Bold Italic capitals for headings, Open Sans for body text, and Roboto Mono for figures.
- **Angle:** Every slant is the 10 degrees of the 2713 mark, leaning right.

### Launch page adaptations

- **Code and sample reports:** These use Roboto Mono, which the guide reserves for figures.
- **Neutral tints:** The illustrated stands and code panel use greys between the palette values so shapes stay distinct.
- **Motion:** With reduced motion turned on, or without JavaScript, the page shows the finished state of every animation.

### Simulator page

Source: `src/pages/simulator.astro`, `src/styles/simulator.css`, and `src/scripts/launch/simulator.ts`. All wording is in `src/data/simulator-copy.ts`. It shares the launch page's header, footer, logos, colors, and type.

- **Venue map:** Relay phones are always outlined in white, Clear Sky fills any device carrying a report, and True Red marks a report that arrived.
- **Results chart:** One measure in Cool Grey 7, with the chosen crowd size in True Red. Every bar has its value beside it.
