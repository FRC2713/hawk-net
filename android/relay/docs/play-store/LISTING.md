# Google Play Store Listing Copy — HawkNet Relay

Ready-to-paste text for Google Play Console (`org.frc2713.hawknet.relay`).

## App Details

- **App name:** `HawkNet Relay`
- **Short description (77 / 80 chars):**
  `No internet. No QR codes. Automatic, private BLE Relay Peer for FRC scouting.`
- **Full description:**

```text
No internet. No QR codes. Fully automatic. Fully private.

From the makers of QRScout, HawkNet Relay turns your Android phone or spare pit tablet into an offline Bluetooth Low Energy (BLE) Relay Peer for the HawkNet venue Mesh at FIRST Robotics Competition (FRC) events.

Competition venues prohibit rogue Wi-Fi hotspots in the stands, cellular reception drops during busy matches, and scanning QR codes after every match slows scouters down. Install HawkNet Relay on mentor phones, parent phones, or spare pit tablets to help nearby scouting tablets pass encrypted Records across the stands—without Wi-Fi, cellular data, or reading a single byte of any team's scouting data.

KEY FEATURES
• Zero Internet Permission: HawkNet Relay does not declare Android's INTERNET permission and cannot contact any server.
• Blind & Zero-Knowledge (AES-256-GCM): Subscribes to zero Channels, holds zero decryption keys, and only holds and forwards opaque encrypted Envelopes.
• Zero Location Permission: Uses Android 12+ Bluetooth scanning with neverForLocation and a random 4-byte Peer ID.
• Pocket Mode: Runs quietly with the screen off via a connected-device foreground service, auto-pausing below your battery floor (default 20%) and auto-resuming when plugged in.
• Dedicated Station Mode: Plug in a spare phone or tablet to pin Backbone Relay Willingness with a dim, OLED burn-in-safe ambient status display.
• Generous Self-Cleaning Relay Buffer: Holds up to 32 MB total (4 MB per Channel) and expires Records automatically after up to 24 hours.

From the makers of QRScout — built open-source by Red Hawk Robotics (FRC Team 2713).
```

## Privacy Policy URL

`https://github.com/FRC2713/hawk-net/blob/main/android/relay/PRIVACY.md`

## Data Safety Form

- **Does your app collect or share any of the required user data types?** `No`
- **Is all of the user data collected by your app encrypted in transit?** N/A (zero data collected; zero `INTERNET` permission)

## Foreground Service Declaration (`FOREGROUND_SERVICE_CONNECTED_DEVICE`)

- **Core functionality justification:**
  `HawkNet Relay is a dedicated offline Bluetooth Low Energy (BLE) Relay Peer for robotics competition scouting tablets. It maintains local BLE advertising, scanning, and short GATT Sync Sessions with nearby HawkNet Peers while the user's phone is locked in their pocket so encrypted scouting Records can hop across a competition venue without Wi-Fi or cellular service. An ongoing status notification displays live nearby Peer and relayed Record counts and provides a one-tap Stop button.`
- **Demo video:** Record a 15–30 second screen recording showing: (1) tapping Start Relay in the app, (2) locking/leaving the app while the persistent status notification appears showing live Peer counts, and (3) tapping Stop in the notification to stop the foreground service.

## Graphics

- **App icon (`512 × 512`):** `docs/play-store/promo/app-icon-512x512.png` (SVG master: `docs/play-store/promo/app-icon-512x512.svg`)
- **Feature graphic (`1024 × 500`):** `docs/play-store/promo/feature-graphic-1024x500.png` (SVG master: `docs/play-store/promo/feature-graphic-1024x500.svg`)
- **Promotional phone slides (`1080 × 1920`, 9:16):**
  - `docs/play-store/promo/01-venue-mesh-1080x1920.png` (`.svg`)
  - `docs/play-store/promo/02-zero-knowledge-1080x1920.png` (`.svg`)
  - `docs/play-store/promo/03-pocket-mode-1080x1920.png` (`.svg`)
  - `docs/play-store/promo/04-station-mode-1080x1920.png` (`.svg`)
- **Promotional tablet / landscape banner (`1920 × 1080`, 16:9):** `docs/play-store/promo/tablet-banner-1920x1080.png` (`.svg`)
- **Generator script:** `python3 docs/play-store/promo/generate_promo_svgs.py` (regenerates all SVG masters and PNG renders from the pinned `hawk-brand` assets)
