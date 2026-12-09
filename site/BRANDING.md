# HawkNet docs site branding record

This documentation site follows the Red Hawk Robotics (FRC Team 2713) brand guidelines from `FRC2713/hawk-brand`.

- **Consumed `hawk-brand` revision:** `5e7e99ed61cb263f0626428bae1e26e73598a6c0`
- **Vendored fonts:** `Barlow` (400, 600, 700, 700 italic), `Barlow Condensed` (700 italic), `Open Sans` (400, 600), and `Roboto Mono` (400, 700) in `src/assets/fonts/` with their original license files.
- **Vendored logos:** Unmodified `wing-single-red.svg`, `wing-single-white.svg`, `lockup-red.svg`, and `lockup-white.svg` in `src/assets/brand/` (plus `public/favicon.svg`).
- **Color tokens:** Exact palette values from `brand/tokens.json` (`#BA0C2F` True Red, `#333333` Charcoal, `#000000` Black, `#A3A19E` Cool Grey 7, `#F2F2F2` Light Grey, `#FFFFFF` White, `#5FC7BA` Light Teal).

## Starlight adaptations

- **Dark theme surfaces and contrast:** Starlight provides both light and dark modes. Dark mode uses Charcoal (`#333333`) and deeper neutral charcoal shades (`#1A1A1A`, `#222222`) for code/chrome contrast, with Light Teal (`#5FC7BA`) for dark-mode links and active states and True Red (`#BA0C2F`) for primary buttons and section rails.
- **Heading casing:** Major display titles (`h1`) use Barlow Bold / Barlow Condensed Bold Italic as specified in `brand/updates.md` (December 7, 2026). Body headings (`h2`, `h3`) use Barlow SemiBold/Bold in sentence case for long-form technical documentation readability while preserving the brand typeface hierarchy.
- **Monospace code blocks:** Expressive Code blocks use `Roboto Mono` alongside numeric tables (right-aligned with `font-variant-numeric: tabular-nums`).
