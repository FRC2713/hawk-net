# HawkNet Relay Branding

Visual identity record for `FRC2713/hawk-net-relay`.

## Consumed `hawk-brand` revision

- Repository: `https://github.com/FRC2713/hawk-brand`
- Commit SHA: `e8dfbb0be2c81c817b37b7c811f72ed3ae2a3161`
- Source files consumed: `agents/hawk-apps.md`, `BRAND.md`, `brand/updates.md`, `brand/tokens.json`, `assets/manifest.json`, `assets/logos/2713-red.svg`, `assets/logos/2713-white.svg`, and `assets/fonts/*`.

## Palette mapping

Defined in `app/src/main/java/org/frc2713/hawknet/relay/ui/theme/Theme.kt`:

- **True Red (`#BA0C2F`)**: primary CTA fill, active relay pulse ring, rule/warning callout rails, header rule, syncing status chiclet fill, adaptive launcher icon background.
- **Charcoal (`#333333`)**: light-mode body text, dark-mode borders, status chiclet text on Light Teal and Cool Grey 7.
- **Black (`#000000`)**: OLED background for Dedicated Station Mode (`StationAmbientScreen`).
- **Cool Grey 7 (`#A3A19E`)**: light-mode borders, dark-mode secondary text, paused/pending status chiclet fill.
- **Light Grey (`#F2F2F2`)**: light-mode card/panel/callout surfaces, dark-mode primary text.
- **White (`#FFFFFF`)**: light-mode page background, reversed text/icons on True Red, white 2713 mark on dark surfaces.
- **Light Teal (`#5FC7BA`)**: context callout rails, icons, syncing/backbone highlights, in-sync status chiclet fill (with Charcoal text), and dark-mode interactive link/emphasis text. Never used as small text on white or light grey.

## Typography

All fonts are bundled locally in `app/src/main/res/font/` with zero network font fetching (required by both `hawk-brand` and HawkNet Relay's zero-internet policy):

- **SF Sports Night** (`sf_sports_night.ttf`, copied verbatim from `hawk-brand/assets/fonts/sf-sports-night.ttf`): uppercase titles and major section headings, using its supplied slant without synthetic bold or italic.
- **Barlow** (`barlow_regular.ttf`, `barlow_semibold.ttf`, `barlow_bold.ttf`, `barlow_bold_italic.ttf`): smaller headings, card headers, button labels, and status chiclets.
- **Open Sans** (`open_sans_regular.ttf`, `open_sans_semibold.ttf`): body copy and subtitles.
- **Roboto Mono** (`roboto_mono_regular.ttf`, `roboto_mono_bold.ttf`): numeric figures only (peer counts, record counts, buffer size, durations, battery percentage, Peer ID hex, RSSI dBm) with tabular numerals (`tnum`). Non-numeric card values (such as Relay Role) use Barlow.

Font licenses and the SF Sports Night notice are preserved in `docs/font-licenses/`.

## Marks & icons

- `app/src/main/res/drawable/ic_brand_2713_red.xml` and `ic_brand_2713_white.xml` preserve the exact `viewBox` (`0 0 849.61 247.09`), path geometry, and `#BA0C2F` / `#FFFFFF` fills from `hawk-brand/assets/logos/2713-red.svg` and `2713-white.svg`.
- Rendered exclusively via `BrandNumeralMark`, which enforces the `24.dp` minimum height and half-height (`12.dp`) clear space on all four sides on flat backgrounds.

## App-specific adaptations

| Adaptation | Reason | Status |
| --- | --- | --- |
| Lossless `.woff2` to `.ttf` conversion for Barlow, Open Sans, and Roboto Mono | Android `res/font/` requires `.ttf`/`.otf` and does not load `.woff2`. Files were decompressed directly from the pinned `hawk-brand/assets/fonts/*.woff2` binaries. | Approved Android platform requirement |
| Dark mode surface ramp (`#141414` page, `#1E1E1E` cards, `#2A2A2A` callouts) and Light Teal dark-mode link/emphasis color | Matches the Hawk apps dark mode standard so interactive text passes WCAG AA on dark surfaces (True Red text on `#1E1E1E` is 2.7:1). | Standard Hawk app adaptation |
| Pure `#000000` OLED ambient screen in `StationAmbientScreen` | Prevents screen burn-in on plugged-in pit/stand phones running Dedicated Station Mode for full competition days. Uses only `Black`, `Charcoal`, `LightGrey`, `CoolGrey7`, `TrueRed`, and `LightTeal`. | App-specific functional requirement |
| Adaptive launcher icon uses flat True Red `#BA0C2F` field with the unmodified White single-wing R mark (`wing-single-white.svg`) and a Light Teal `#5FC7BA` mesh constellation on top | Uses the supplied single-wing R vector geometry on a flat True Red field without shrinking the 2713 numeral mark below minimum cap height. | Follows `BRAND.md` §2, §8 & §9 |
