# TAK-XVoice

An ATAK voice plugin focused on operational use cases that existing
options don't cover well: correct Bluetooth audio routing, predictable
auto-reconnect, a curated model for external PTT hardware, and a
foundation for bridging server-mediated voice to mesh radios.

Published under the **Texas-TAK** banner — the project's public brand.
The plugin carries Texas-TAK visual identity: the geometric
walkie-talkie mark (an octagonal radio body with antenna, signal
chevrons, a PTT bump, and a speaker waveform) and the Texas TAK brand
kit palette — Honey (`#E8A33D`) on Hive Black — applied across the PTT
page, Settings, the in-ATAK toolbar icon, and the app/launcher icon.
Colour carries one meaning each and is kept quiet: Honey marks voice
activity, Bluebonnet marks system / network state, and Texas Red means
you are transmitting. The toolbar icon renders the same walkie-talkie
as a silhouette so ATAK tints it with the brand Honey.

The public app name — the Google Play listing title and the label ATAK
shows when it discovers the plugin — is **Texas TAK-XVoice**. The
in-plugin title bar shows the **XVoice** wordmark beside the brand mark.
The repository, Gradle project, and Android package names are unchanged
(`TAK-XVoice` / `com.atakmap.android.xv.plugin`); only the
user-facing display name carries the full brand.

## Status and intended use

**TAK-XVoice is provided for non-mission-critical use only.** It is
distributed under Apache 2.0 (see [LICENSE](LICENSE) and
[NOTICE](NOTICE)) and comes with **no warranty of any kind, express or
implied**, including no warranty of merchantability, fitness for a
particular purpose, or non-infringement. Do not rely on this plugin as
the sole means of communication for any life-safety, public-safety,
military, or other mission-critical application. Operators assume all
risk associated with its use.

The plugin is under active development. Interfaces, defaults, and
on-wire behavior can change between builds while the codebase
stabilizes.

## Why this exists

TAK-XVoice began as a response to gaps in the existing VX voice plugin
that made it difficult to run ATAK the way volunteer comms operators
actually use their phones in the field:

- **No broad external-PTT support.** VX did not integrate cleanly with
  the range of Bluetooth speakermics and BLE PTT pucks that operators
  had already invested in. XV registers external buttons per-MAC
  address and ships with vetted defaults for a small, curated set of
  hardware (see below).
- **Audio routing that fought the rest of the phone.** With VX in the
  loop, keeping music, navigation prompts, and ATAK alerts flowing to
  their normal outputs while driving between event checkpoints was
  awkward at best. XV treats the BT speakermic as XV-exclusive comms
  gear and only engages HFP/SCO while the mic is actually open, so
  A2DP media and ATAK's own audio keep working the way the operator
  expects.
- **A place to add functionality without forking the world.** XV is a
  clean surface to iterate on features like configurable talk-permit
  tones, an LMR-style emergency button, and the mesh / multicast work
  described below.

The near-term focus is **mobile-connectivity reliability** — Wi-Fi ↔
cell handoff, fast reconnect, Bluetooth stability across audio-plant
edge cases, and correct behavior on locked/sleeping phones. Once that
baseline is solid, the roadmap moves toward **multicast and
decentralized voice**: server-optional operation, mesh-radio
interoperability via standard RTP framing, and per-frame AEAD with
distributed key election so a channel can keep running when the server
is gone. The mesh-voice failover path that delivers this is
implemented behind an opt-in toggle (see "What's different") but is
**alpha and testing-only** — off by default, not comprehensively
tested, and with a known bridge issue on congested networks; do not use
it outside of testing until it has been validated against real event
traffic.

## Hardware philosophy — curated, not exhaustive

The goal is **not** to claim support for every Bluetooth PTT device on
the market. Each device that ships as "supported" is deliberately
curated — sourced, integrated, and validated against real event
traffic — so operators can trust that what's listed actually works
under load. New hardware is added on that basis, not on a spec-sheet
claim. If a device isn't listed as supported, it isn't yet.

## Primary mission

The initial deployment target is **volunteer communications teams
supporting public-service events** — parades, bike rallies, triathlons,
marathons, 5Ks, and similar community events where a small comms crew
covers a large geographic footprint over a few hours and needs
lightweight, phone-first voice that plays nicely with the operator's
music, GPS, and ATAK situational picture.

One volunteer organization put TAK-XVoice into production just a
couple of weeks after the first working build, and it has been running
in event traffic since. Work continues on maintenance, stabilization,
and feature polish.

## What's different

1. **Audio routing.** The plugin treats your Bluetooth speakermic as
   XV-exclusive comms gear while Spotify, navigation, ATAK alerts, and
   BYO headphones keep working on their normal paths. HFP/SCO is only
   engaged while you transmit. Plugin load and channel join do not engage
   SCO — unless you turn on the optional, not-recommended Low latency
   mode (Settings › TX/RX › Advanced), which holds the link open the whole
   time you're in a channel (still no open mic).

2. **Auto-start.** XV remembers the last-used mission and auto-reconnects
   on plugin start. A configurable startup mission is also available for
   fleet-managed deployments — no need to re-open and re-join after every
   ATAK restart.

3. **Bluetooth and on-device PTT buttons.** XV registers BT speakermic
   buttons per-MAC for the curated device list — SPP-based hardware
   (AINA APTT V1 and similar Pryme speakermics) and BLE GATT devices
   (AINA APTT V2, Pryme BT-PTT-Z). It also drives the programmable
   hardware keys built into curated ruggedized handsets, alongside any
   bonded speakermic:
   - **Samsung Active Key** (Galaxy Tab Active5, XCover6 Pro / 7, Tab
     Active4 Pro, Tab Active3) — the side Active Key becomes a PTT
     source. See [docs/hardware/samsung-active-key.md](docs/hardware/samsung-active-key.md).

   These rows appear only on hardware that actually has the keys. The
   Samsung Active Key is switched on by assigning it to XV in Samsung's
   own settings (XV deep-links to that screen); it then works in the
   foreground, backgrounded and with the screen locked — no accessibility
   service or special permission involved.

4. **Reachability-aware BT device picker.** On plugin load, XV restores
   the last-connected speakermic when it's actually reachable and
   otherwise auto-picks the first live device — a bonded-but-off puck
   no longer wins over a powered speakermic. The Settings picker paints
   unreachable rows dim and non-tappable so operators can see at a
   glance which pairing is live. If a picked BT device stays
   unreachable for 15 s during a session, XV falls back to the phone
   speaker while preserving the operator's preferred MAC so audio
   returns to BT as soon as the device reconnects.

5. **TX startup hardening.** XV suppresses a known Android route-settle
  race at capture start (initial unresolved route to first stable
  route) so it does not trigger a false in-place restart. If a real
  in-place capture restart occurs during an active burst, XV now
  reapplies start-of-stream stabilization (short hold plus leading
  frame drop) before encoding resumes.

XV also adds:

- **Fixed, predictable button map** — every supported speakermic
  keys the same way: PTT → channel 1, secondary PTT → channel 2
  (channel 1 when channel 2 is off), emergency button → ATAK alert.
  The mapping is deliberately not remappable; Settings › Devices shows
  it read-only on each device's card, and swapping channels is the one
  way to invert which button keys which net.
- **Compact main panel** — one row per channel (slot badge, channel
  name, who is talking, and a large PTT button about half the row wide).
  The panel opens only as tall as it needs instead of half the screen.
  A pressed PTT greys instantly and turns red only once the
  transmission is confirmed, so red always means on the air; a refused
  press flashes DENIED with the deny tone. A row dims when its channel
  has no live link, and the status line says why voice is off (with a
  tap to connect or to fix a server refusal). During any phone call,
  ringing included, channel audio is ignored (not played, not kept) and
  the panel says so.
  A **Left-handed** setting (Settings › TX/RX) moves the PTT buttons to
  the left edge.
- **PTT buttons on the map** — while the XV main panel is closed, hex
  PTT buttons for channel 1 (and channel 2 when on) sit on the map edge,
  docked with ATAK's own widgets so they stay clear of the compass and
  scale bar. They show who is talking and turn red while you transmit.
  On by default; turn them off in Settings › TX/RX. They follow the
  left-handed setting. Opening the main panel hides them (releasing a
  held button), since it has its own PTT; Settings, the channel list
  and the members view keep them on the map so you can still transmit
  while adjusting settings. Tapping a channel opens one searchable
  channel list with **[1] [2]** pills per row, subchannels indented,
  and **Swap** in its header; long-press a channel to share it or for
  mesh options. Tapping **[2]** adds or removes channel 2 in one tap;
  Swap can be undone for a few seconds.
  With channel 2 off, its row becomes "+ Add channel 2". The 👥 count
  on a row opens that channel's member list.
- **Two live channels, swappable** — channel 1 (keyed by PTT1) and an
  optional channel 2 (keyed by PTT2; PTT2 keys channel 1 when channel
  2 is off; while channel 2 is on but not yet live, PTT2 is refused
  rather than falling back to channel 1) are both remembered across
  restarts. The button-to-channel
  binding is fixed; **Swap** exchanges the two channels in place on the
  live connection (no reconnect) and is unavailable while keyed or on a
  direct call. If the server refuses one side, the swap is undone.
- **Server-side channel moves and links** — an admin can move either
  channel from any Mumble client, and the move is remembered, except
  that channel 2 is never saved onto channel 1's channel: there it keeps
  its last separate channel, so it comes back after a reconnect. If
  channel 2 lands in channel 1's channel, or the two channels are linked
  on the server, XV treats them as one: each talker is heard once, PTT2 keys
  channel 1 under channel 1's listen-only rule, and your own voice is
  never played back to you. Channel 2 keeps its own channel name and
  gets a blue link badge on its hex (its map PTT is also greyed out), but
  PTT2 stays usable, and a toast says when the channels start or stop
  sharing. A move under a
  live transmission ends it; press again to talk on the new channel.
- **LMR-style emergency button** — short press fires an ATAK alert;
  long press (1 s) cancels. Which alert is set in Settings › Devices
  (911 by default; Ring The Bell, Troops In Contact or Geo-fence
  Breached), and the button can be turned off there behind a two-step
  confirmation. (Inrico
  BT02: the button sends a single pulse, so it fires only; cancel in
  ATAK.)
- **Configurable Talk Permit Tones** (ASTRO 25 / Nextel / DMR / MOTOTRBO
  / None) for operators transitioning from public-safety LMR systems.
- **Mumble + multicast channels under a single UX** — transport is an
  implementation detail. Mumble uses the device's ATAK enrollment cert
  for TLS auth (the server's own entry, else ATAK's default certificates,
  as a data package that sets only the global ones leaves them) and
  refuses a server whose certificate does not name the host it connects
  to; the multicast leg joins a deterministic UDP group
  derived from the server hostname + channel name (the `xv-mcast-v1`
  scheme), so any two devices on the same server and channel compute
  the same group and port with zero coordination. An operator can pin
  a specific group/port per channel instead — required for
  OpenMANET-compatible interop groups.
- **Mission auto-channels (opt-in)** — behind a toggle on the
  Settings › Server tab that defaults off. When enabled, the operator's active ATAK mission drives the
  primary voice channel: XV derives a deterministic channel name from
  the mission (the channel name simply *is* the mission), creates it on
  the server if it doesn't exist and the server allows it, and joins it
  — so a whole mission team lands on one voice channel with no manual
  coordination. Moving off the channel by hand hands control back until
  the mission changes, and if the server refuses channel creation the
  operator is told rather than left waiting. With mesh voice on, the
  mission channel's multicast failover leg comes up automatically
  (same channel-name-keyed derivation). XV takes the active-mission
  set from a documented broadcast, so a fleet MDM, the ATAK Data Sync
  tool, or a companion plugin can supply mission context; native
  auto-detection of Data Sync missions is a follow-up.
- **Mesh-voice failover (ALPHA — testing only)** — behind a
  master toggle that defaults off. When enabled, every joined channel
  gets an auto-derived multicast leg that carries voice when the Mumble
  server is unreachable, with automatic failback once the server
  recovers. Includes per-frame AEAD (ChaCha20-Poly1305) with
  TAK-cert-wrapped channel keys and distributed key election;
  active-active and auto-derived-failover per-channel modes; auto-bridge
  election so a server-connected client relays voice to peers who have
  gone dark; and an offline comms-plan carrier (QR / passphrase-locked)
  plus peer-beacon discovery for fully server-less operation. An
  OpenMANET-compatible cleartext RTP profile (RFC 3550 + 7587: payload
  type 111, 20 ms Opus packets, stream-monotonic sequence numbers) and
  a raw-Opus wire mode for legacy VX peers provide mesh-radio interop.
  Implemented and unit-tested, but not yet verified on-air against a
  live OpenMANET node, and
  **alpha and not comprehensively tested; do not use outside of
  testing.** It stays off by default; there is a known bridge issue on
  congested networks under investigation. Do not rely on it
  operationally until it graduates.
- **Radio bridge (EXPERIMENTAL — testing only)** — links one RF radio
  into a Mumble channel through a USB audio interface cable with
  audio-triggered PTT, so people outside cellular coverage who carry
  only a radio can talk with people on XV. Off by default and
  configured from a full-screen guided setup on the Radio tab: radio
  service (FCC rule part, which sets the transmit default), call sign,
  RF net, the server channel picked from the server's list, and which
  voice channel on the bridge phone carries it (channel 1 or 2; it
  stays pinned to that channel through swaps). The bridge runs as its
  own Mumble session (`…B1`) and publishes its status over CoT and in
  its Mumble comment. XV owns the cable exclusively through a native
  USB driver, so no other phone audio can key the radio; receive audio
  gets noise reduction and auto gain; transmit is receive only or open
  to anyone the server lets speak in that channel, with a configurable
  transmit time limit. Who may key the radio is decided by the server's
  channel permissions. Requires Android's *Disable USB audio routing*
  developer option. Automatic station ID is not implemented yet, and
  the bridge has not been validated end to end on real event traffic,
  so no cable or radio is listed under Hardware tested. Design:
  [`docs/radio-bridge-design.md`](docs/radio-bridge-design.md).

## Roadmap

- **Now:** mobile-connectivity reliability — Wi-Fi/cell handoff, fast
  reconnect, BT stability across audio-plant edge cases, background
  behavior on locked phones. Field-validating the opt-in mesh-voice
  failover path against real event traffic before it graduates to on
  by default. Field-validating the experimental radio bridge end to end
  (live receive and keyed transmit) and adding automatic station ID.
- **Next:** promote mesh-voice failover to a supported feature once
  validated; comms-plan import UX (QR scan / passphrase entry) and the
  discovered-channels picker; native ATAK Data Sync mission detection
  to drive the mission auto-channels feature without an external
  broadcast; OpenMANET interop testing against live mesh hardware;
  radio bridge support for control-capable radios, with radio settings
  mirrored to ATAK over CoT.
- **Later:** additional curated hardware as devices are validated in
  the field, and NFC / data-package comms-plan carriers alongside the
  QR and passphrase forms.

## Reporting issues

If you find a defect or see an opportunity for improvement, please
open a GitHub issue on this repository so it can be discussed and
tracked. Please **do not** paste operator-identifying information into
issues — no real Bluetooth MAC addresses, TAK server URLs, callsigns
of live operators, unit or organization names, or GPS coordinates
tied to a real deployment. Redacted / example values (`AA:BB:CC:DD:EE:FF`,
`tak.example`, `Alpha` / `Bravo`) are fine and preferred.

## Acknowledgments

Special thanks to **Bernie, K5BP**, for jumping in head-first —
helping build this out, hammering on it in the field, and pushing it
to where it is today. This project would not be in the shape it is
without his time and testing.

## Build

Drop the ATAK CIV SDK jar in place (gitignored, not bundled):

```powershell
Copy-Item C:\path\to\ATAK-CIV-5.6.0.17-SDK\main.jar `
          app\libs\main.jar
```

Then:

```powershell
.\gradlew test                   # unit tests
.\gradlew ktlintCheck            # style
.\gradlew assembleCivDebug       # loads on developer SDK ATAK
.\gradlew assembleCivRelease     # for TPP signing pipeline
.\gradlew tppArchive             # build/tpp/xv-tpp-source-<ver>-{5.6,5.7}.zip
```

The plugin must be signed through the TAK Third-Party Plugin pipeline
to load on Play Store ATAK. The `tppArchive` task produces a source
zip for each ATAK baseline (5.6 + 5.7) ready to upload to the TPP
portal.

For Google Play, publish the `app-civ-release.aab` TPP returns,
unmodified. Play re-signs the APKs with its own key, so ATAK validates
a Play-installed plugin through the TPP code-transparency signature
inside that bundle; a locally built AAB lacks it and ATAK reports the
plugin signature as INVALID. Check a bundle with
`scripts/verify-play-aab.ps1` (the Play deploy workflow enforces it).

## Hardware tested

Test devices:

- Pixel 9 Pro (primary test device)
- Motorola legacy Android (AINA APTT V1 SPP rig)
- Samsung Galaxy Tab (XV + existing voice-plugin coexistence)

Curated / supported speakermics and external PTT hardware:

| Rank / Tier | Device | Transport | Status & Notes |
| --- | --- | --- | --- |
| **#1 Recommended** | **AINA APTT V2** | Classic HFP + BLE GATT | Primary recommended speakermic. Full PTT, secondary channel, and LMR-style emergency (short press triggers; 1s long press disables / turns off emergency directly from the mic). |
| **#2 Recommended** | **AINA APTT V1** | Classic HFP + BR/EDR SPP | Proven fallback speakermic with full PTT, secondary channel, and LMR-style emergency (short press triggers; 1s long press disables / turns off emergency directly from the mic). |
| **Budget / Experimental** | **Inrico BT02 (B02)** | Classic HFP + companion BLE | **Limited support — available for testing, subject to removal.** Included due to interest in lower-cost speaker-mics. Budget capabilities: lower mic gain/fidelity than AINA (XV applies a `+5 dB` SCO software boost); **emergency button ONLY triggers (2s hold) and CANNOT disable/disarm** — you must turn off an active emergency in the ATAK app (unlike AINA Voice Responders, where a long press disables it); top button unmapped. See [docs/hardware/inrico-bt02.md](docs/hardware/inrico-bt02.md). |
| **External Button** | **Pryme BT-PTT-Z** | BLE GATT (HM-10 UART) | Button-only external PTT puck (no speaker/mic). See [docs/hardware/pryme-bt-ptt-z.md](docs/hardware/pryme-bt-ptt-z.md). |

Curated / validated ruggedized handsets (on-device hardware keys):

- Samsung Galaxy Tab Active5 (SM-X308U) — Active Key PTT, foreground,
  background and locked screen (via Samsung's native key mapping). See
  [docs/hardware/samsung-active-key.md](docs/hardware/samsung-active-key.md).

This list only includes devices that have been integrated end-to-end
and validated against event traffic. Additional hardware is added the
same way — one device at a time, once it's been tested. Other chassis
that share these keys (other XCover / Tab Active models) are gated on
by model prefix but are not yet validated.

Retired hardware — the Sonim XP10 (XP9900) was carried as a supported
device and has since been dropped. It did not meet the stability bar
this list implies, and its Bluetooth problems made it a poor target for
custom button integration. See
[docs/hardware/sonim-xp10.md](docs/hardware/sonim-xp10.md) for the full
rationale. Retiring a device is part of the same curated policy as
adding one: the list is only worth reading if entries can leave it.

## Export notice

This software is provided for lawful use only and must not be
downloaded, used, or re-exported in violation of US export control or
sanctions laws, including to embargoed countries or restricted
parties. This repository does not include the TAK SDK, which must be
obtained separately from tak.gov under its own license terms.

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
Distributed **as-is, without warranty**. See the "Status and intended
use" section above.
