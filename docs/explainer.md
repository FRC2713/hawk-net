# HawkNet, explained

This page explains what HawkNet does and how it works in plain English — no networking background needed. If you want the byte-level specification, read [PROTOCOL.md](../PROTOCOL.md).

## The problem

At an FRC competition, scouts fill out a report on a tablet after every match. Those reports need to get to the strategy team, who are often sitting in the pits or clear across the stands.

The usual ways of moving data break down at events:

- **Wi-Fi.** FRC venue rules restrict Wi-Fi networks in the stands, and you can't count on venue Wi-Fi during matches.
- **Cell service.** Put thousands of people in one arena and cell data slows to a crawl right when matches end.
- **QR codes.** They work, but someone has to walk around scanning every tablet after every match. It's slow, and reports get missed.

FRC's venue rules restrict Wi-Fi, not Bluetooth. HawkNet moves scouting reports between Android 12+ tablets automatically over Bluetooth Low Energy — with no internet connection, no central server, and no scanning QR codes after every match.

## Bluetooth Low Energy

![Tablets broadcasting short Bluetooth announcements and syncing when their data differs](images/explainer/1-ble-advertising.gif)

Bluetooth Low Energy (BLE) is the low-power radio built into wireless earbuds, smartwatches, and modern Android phones and tablets. It doesn't need a router, a password, or the internet. Two devices just have to be close enough to hear each other — indoors in a crowded arena, usually tens of meters at most.

HawkNet uses two basic BLE features:

1. **Advertise.** A device periodically broadcasts a tiny message to anyone nearby without connecting. A HawkNet tablet advertises just 12 bytes: a random 4-byte ID (its **Peer ID**) and a short fingerprint of every report it currently holds. (The GIF calls that fingerprint a "data version"; the spec calls it the **State Digest**.)
2. **Connect.** Two devices open a direct Bluetooth connection (a **Sync Session**) and swap data.

That fingerprint is what keeps batteries happy. If a nearby tablet's fingerprint matches yours, you already have the exact same reports, so neither tablet connects. If the fingerprints are different, one tablet connects, they compare what they have, and each sends only the reports the other is missing. Then they disconnect and go back to listening.

## Mesh networks

![A hub-and-spoke network failing when its router goes down, next to a mesh network that routes around a missing tablet](images/explainer/2-star-vs-mesh.gif)

Most networks you use every day are hub and spoke: your phone talks to a Wi-Fi router, and the router talks to everything else. If the router goes down, everyone is cut off.

A **Mesh** has no hub. Every phone or tablet running a HawkNet app (called a **Peer**) talks directly to whichever Peers are in range and passes data along for each other. If one tablet leaves or runs out of battery, reports simply take another path.

## How a report gets from the stands to the pits

![A scouting report spreading tablet to tablet in the stands, then carried to the pits by a scout who walks over](images/explainer/3-reports-hop-across-venue.gif)

When a scout saves a report, HawkNet stores it as an immutable **Record** and updates the tablet's State Digest. Nearby Peers spot the new digest, connect, and copy the Record. Their digests change too, so the next nearby Peers pull it, and so on. Each transfer is one hop.

The stands and the pits are usually too far apart for a single Bluetooth link. HawkNet crosses that gap because people move around. A scout or mentor walking to the pits brings along every report their tablet picked up, and those reports automatically spread to the pit tablets as soon as they come in range. Nobody has to tap a sync button.

Because every Record has a unique ID and never changes once saved, copies can't conflict and the same report never shows up twice.

## Sharing the Mesh with other teams, safely

![A locked report passing through another team's tablet, which can't open it, then being unlocked by the team's own strategy lead](images/explainer/4-encrypted-relay.gif)

Every team using HawkNet joins the same venue-wide Mesh, so more tablets — and spare Android phones running [HawkNet Relay](../android/relay/README.md) — mean more paths for everyone. That only works if no team can read anyone else's scouting data.

Every Record is encrypted with **AES-256-GCM** (the same family of encryption your browser uses for HTTPS) before it ever leaves the tablet that created it. Each team's reports belong to a private **Channel**, and only tablets holding that Channel's 256-bit key can unlock them.

Another team's tablet (or a mentor's phone running HawkNet Relay) can still carry your reports. All it sees is a locked **Envelope** with a few routing labels on the outside: a Record UUID, an opaque Channel code (never your team number or Channel name), an expiration timer, and how many hops it has taken. It can't open the Envelope, and if anything tampers with the contents or labels, your tablets reject it. Only the hop count is allowed to change along the way.

Peers set aside a limited **Relay Buffer** for other teams' Records and drop them after two hours or eight hops, so other teams' traffic can never fill up your tablet or push out your own data.

Joining your team's Channel takes a few seconds: the lead scout opens a **Channel Invite** QR code once at the start of the event, and everyone else scans it. After that, tablets sync on their own for the rest of the competition.

## How fast is it?

HawkNet is still early (`v1.0.0-alpha.3`) and hasn't been proven at a full competition yet, but we tested it on seven Samsung Galaxy Tab A11+ tablets spread across rooms (`-62` to `-102 dBm`). Each tablet created 20 reports at the same moment — 140 reports in all. Every tablet had all 140 within 28 seconds, without anyone touching a screen.

HawkNet also compresses reports before encrypting them, shrinking a typical 2 KB JSON scouting report to about 800 bytes over the air.

## What you actually do as a scout

1. Scan your team's Channel Invite QR code once at the start of the event.
2. Keep the scouting app open and Bluetooth turned on.
3. Scout matches. Reports show up on the strategy tablets automatically — within seconds when Peers are nearby, or as soon as someone walks over to the pits.

*(Android 12 or newer is required. There is no iOS version yet — see [#23](https://github.com/FRC2713/hawk-net/issues/23) if you want to help design one.)*

## Vocabulary

These are the core terms you'll see in the code and docs. [GLOSSARY.md](../GLOSSARY.md) has the complete list.

| Word | Meaning |
| --- | --- |
| Peer | A tablet, phone, or other BLE host running a HawkNet app. |
| Mesh | All participating Peers passing Records along across one or more hops. |
| Record | One saved, immutable piece of data, such as a match scouting report (`match_report`). |
| Channel | A team's private, encrypted set of Records. |
| Channel Invite | The QR code or URI that gives a tablet a Channel's key. |
| State Digest | The short fingerprint a Peer advertises so others can tell whether it has new Records. |
| Sync Session | One BLE connection where two Peers swap the Records each is missing. |
| Relay Buffer | The limited space a Peer sets aside to temporarily carry other teams' Records. |

## Want to go deeper?

- [README](../README.md) shows how to add HawkNet to an Android app, help test HawkNet Relay, or check out the ESP32 relay firmware.
- [PROTOCOL.md](../PROTOCOL.md) specifies every byte sent over the air.
- The GIFs on this page are generated by [tools/make_explainer_gifs.py](tools/make_explainer_gifs.py). Edit and re-run it if the visuals need updating.
