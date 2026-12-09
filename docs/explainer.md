# HawkNet, explained

This page explains what HawkNet does and how it works, starting from the basics. No networking background needed. For the byte-level details, read [PROTOCOL.md](../PROTOCOL.md).

## The problem

At a competition, every scout fills in a report on a tablet after each match. Those reports need to reach the strategy team, usually sitting in the pits or a different part of the stands.

The obvious answers don't work well at events:

- **Wi-Fi.** FRC venues don't allow teams to run their own Wi-Fi hotspots in the stands, and venue Wi-Fi isn't something you can count on.
- **Cell data.** Thousands of people in one arena means the signal drops out exactly when you need it.
- **QR codes.** They work, but someone has to walk over and scan every tablet after every match. It's slow, and reports get missed.

HawkNet moves the reports between tablets automatically using Bluetooth, with no internet connection and no central server.

## Bluetooth Low Energy

![Tablets broadcasting short Bluetooth announcements and syncing when their data differs](images/explainer/1-ble-advertising.gif)

Bluetooth Low Energy (BLE) is the low-power radio inside wireless earbuds, smartwatches and fitness trackers. Every Android tablet has one. It doesn't need a router, a password or the internet. Two devices just need to be close enough to hear each other. Indoors, in a packed arena, that's tens of meters at most.

BLE devices can do two things that HawkNet relies on:

1. **Advertise.** A device repeatedly shouts a tiny message to anyone nearby, without connecting to anybody. A HawkNet tablet advertises 12 bytes: who it is (a random 4-byte ID) and a short fingerprint of every report it has. The GIF calls the fingerprint a "data version". The code calls it the State Digest.
2. **Connect.** Two devices open a private link and send real data back and forth.

The trick is in the fingerprint. If a nearby tablet's fingerprint matches yours, you already have the same reports, so neither tablet does anything and the batteries stay happy. If the fingerprints differ, the two tablets connect, compare lists, and each sends the other only the reports it's missing. Then they disconnect and go back to listening.

## Mesh networks

![A hub-and-spoke network failing when its router goes down, next to a mesh network that routes around a missing tablet](images/explainer/2-star-vs-mesh.gif)

Most networks you use are hub and spoke. Your phone talks to a Wi-Fi router, and the router talks to everything else. If the router goes away, everybody is stuck.

A mesh network has no hub. Each device (HawkNet calls them Peers) talks to whichever Peers happen to be in range, and they pass information along for each other. If one tablet leaves or its battery dies, reports just take another path.

## How a report gets from the stands to the pits

![A scouting report spreading tablet to tablet in the stands, then carried to the pits by a scout who walks over](images/explainer/3-reports-hop-across-venue.gif)

When a scout saves a report, HawkNet stores it as an immutable Record and updates the fingerprint. Nearby Peers notice the change, connect, and copy it. Their fingerprints change too, so other nearby Peers copy it, and so on. Each copy is called a hop.

The stands and the pits are often too far apart for Bluetooth. HawkNet still gets reports across, because tablets move. A scout who walks to the pits for lunch brings every report their tablet picked up, and it spreads to the pit tablets as soon as they're in range. Nobody taps a sync button. People just walk around like they already do.

Every report has a unique ID and never changes after it's saved, so copies can't conflict and the same report never shows up twice.

## Sharing the Mesh with other teams, safely

![A locked report passing through another team's tablet, which can't open it, then being unlocked by the team's own strategy lead](images/explainer/4-encrypted-relay.gif)

Every team using a HawkNet app joins the same Mesh, so more tablets in the building means more paths for everyone. That only works if nobody can read anyone else's scouting data.

So every report is encrypted before it leaves the tablet that wrote it. HawkNet uses AES-256-GCM, the same kind of encryption your browser uses for HTTPS. Each team's reports live in a Channel, and only tablets holding that Channel's key can unlock them.

Another team's tablet can still carry your reports. It sees a locked Envelope with a few labels on the outside: a Record UUID, an opaque Channel code (not your team number), an expiration timer, and how many hops it has taken. It can't open the Envelope, and if it tampers with the contents or the labels, your tablets reject the report. The hop count is the one label that's allowed to change. Tablets only set aside a limited amount of space for other teams' reports, and drop them after two hours or eight hops.

Joining your team's Channel takes a few seconds. The lead scout opens a QR code on their tablet, and everyone else scans it once. After that, the tablet syncs on its own for the rest of the event.

## How fast is it?

We tested on seven Samsung tablets spread across rooms (`-62` to `-102 dBm`). Each tablet created 20 reports at the same time, 140 in all. Every tablet had all 140 within 28 seconds, with no one touching them.

Reports are compressed before they're encrypted, which shrinks a typical 2 KB report to about 800 bytes over the air.

## What you actually do as a scout

1. Scan the team's Channel QR code once at the start of the event.
2. Keep the scouting app open and Bluetooth on.
3. Scout. Reports show up on the strategy tablets on their own, usually within seconds if a tablet is nearby, or whenever someone walks over if not.

## Vocabulary

These are the words you'll see in the code and docs. [GLOSSARY.md](../GLOSSARY.md) has the full list.

| Word | Meaning |
| --- | --- |
| Peer | A tablet (or other BLE host) running a HawkNet app. |
| Mesh | All participating Peers passing Records along across one or more hops. |
| Record | One saved immutable piece of data, such as a match scouting report (`match_report`). |
| Channel | A team's private, encrypted set of Records. |
| Channel Invite | The QR code or link that gives a tablet a Channel's key. |
| State Digest | The short fingerprint a Peer advertises so others can tell whether it has new Records. |
| Sync Session | One connection where two Peers swap the Records each is missing. |
| Relay Buffer | The limited space a Peer sets aside to carry other teams' Records. |

## Want to go deeper?

- [README](../README.md) shows how to add HawkNet to an Android app.
- [PROTOCOL.md](../PROTOCOL.md) describes every byte sent over the air.
- The GIFs on this page come from [tools/make_explainer_gifs.py](tools/make_explainer_gifs.py). Edit and re-run it if the pictures need changing.
