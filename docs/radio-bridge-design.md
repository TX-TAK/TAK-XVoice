# Radio bridge (RF interface) — design

**Status: implemented, experimental, off by default.** Hardware feasibility
was validated by a throwaway spike
([`spikes/usb-radio`](https://github.com/TX-TAK/TAK-XVoice/tree/main/spikes/usb-radio)).
Phases 1 and 2 and most of phase 3 are in the plugin (section 12): native USB
engine, bridge Mumble session, receive with squelch and DSP, keyed transmit,
channel pin, CoT status and a guided setup. The bridge session has been seen
joining its channel on a live server and the keyer was exercised over the
air during the spike; end-to-end receive and transmit through the plugin
against real event traffic has **not** been validated yet. No radio-bridge
hardware is listed as supported: per the curated-hardware policy, an entry in
the README "Hardware tested" list waits until that validation is done.

## 1. Purpose

A **radio bridge** links one RF radio into a Mumble channel through a USB
audio interface cable, so people who are outside cellular coverage and carry
only a radio can talk with people on XV, and vice versa. The first supported
interface is a USB-C audio cable that plugs into a handheld's two-pin
accessory jack (Kenwood-style K1 connector).

Guiding objective (same as the rest of XV): the people using it should focus
on the mission, not the technology. The bridge adds as little operator
configuration as possible, and nothing for ordinary channel members.

Typical use: **one bridge per event**, run by one person (the *control
operator*) who carries the phone, the cable and the radio, positioned where
the radio reaches the dead zone and the phone still has a data link to the
Mumble server.

### Vocabulary

| Term | Meaning |
|---|---|
| Bridge | The background relay on one phone: USB cable ⇄ Mumble channel. |
| Control operator | The person carrying the bridge phone, cable and radio. |
| B-number | Bridge identifier, `B1`, `B2`, … Default `B1`; only matters if an event runs more than one. Its own namespace, never a voice slot. |
| Service code | FCC rule-part tag for the radio service the radio is operating under (section 9). |
| Radio channel | The Mumble channel the bridge joins. Created by the server operator under the event. |

## 2. Decision: separate bridge session, not a third voice slot

Options considered:

1. **Third voice slot (slot 3).** Rejected. PTT-to-channel mapping is fixed
   (PTT1 to channel 1, PTT2 to channel 2), speaker mics only have two
   buttons, and the codebase hard-codes two channels in `SlotRouting`,
   `PttSlotGate`, `CallRxPolicy`, `MeshVoiceManager.channelForSlot` and the
   `Slot` pair in `MumbleTransport`. A third slot touches all of it and adds
   exactly the UX complexity we are trying to avoid.
2. **Turn channel 2's session into the bridge.** Rejected. The operator's mic
   and the radio relay would share one Mumble identity (two talkers
   interleaving on one connection), the bridge would stop whenever the
   operator changes channel, and the server loses a distinct identity to key
   permissions on.
3. **Chosen: a separate bridge connection plus a channel pin on the bridge
   phone only.**
   - The bridge is a third kind of Mumble connection, `…B1`, that does not
     use slot routing. It has no PTT button, no UI slot, no operator
     controls. It relays between the Radio channel and the cable.
   - On the **bridge phone only**, the Radio channel is pinned to the voice
     channel the operator picks: channel 1 (PTT1) or channel 2 (PTT2,
     default). The control operator hears and talks on the radio with that
     PTT like any member of the channel. Channel 1 matters because cheap
     speaker mics have a single PTT button and an operator who only needs one
     net should not be forced onto two.
   - The pin follows the channel: swapping channels 1 and 2 is allowed and
     the Radio channel moves with it. While the bridge runs, the pinned
     channel cannot be changed or re-selected from the channel pickers. The
     channel it displaced is remembered and restored when the bridge stops
     (`RadioChannelPin`, `XvMapComponent.reconcileRadioPin`).
   - For **everyone else** the Radio channel is an ordinary channel they put
     on slot 1 or 2.

Known trade-off: when the server is unreachable the operator still hears the
radio locally (section 6) but cannot transmit to it, because their speech
travels through the server to the bridge connection. A direct local TX path
is the obvious follow-up; it is deliberately out of the first version.

## 3. Architecture

```
 Radio ⇄ K1 plug ⇄ USB cable ⇄ [XV-owned USB audio driver]
                                   │ capture            ▲ playback
                                   ▼                    │
                          squelch + level gate     keyer (key tone,
                                   │               pre-roll, speech, tail)
                       ┌───────────┴──────┐             ▲
                       ▼                  ▼             │
                 local monitor      Opus encode   Opus decode + mixer
                 (phone audio)            │             ▲
                                          ▼             │
                               Bridge Mumble session (…B1)
                                          │
                                  Radio channel (event)
```

- The bridge lives in the existing voice service process (`XvVoiceService` /
  `VoicePlant`) so it shares the Opus pipeline, reconnect engine and
  foreground-service lifetime.
- It is half-duplex like the radio: while keyed (and for the release
  deadtime after), capture is ignored; while the squelch is open, remote TX
  is held (busy lockout).

## 4. Hardware findings (spike, measured)

Device under test: a phone running current Android and the BTECH APRS-K1 Pro
cable, with a handheld on a clear channel. All numbers are from a single
phone/cable/radio and **the cable's sensitivity dial position was not
recorded**; treat thresholds as starting points to be re-validated, and see
open questions.

| Item | Finding |
|---|---|
| USB identity | Class-compliant USB Audio Class 1, VID `0x0020` PID `0x1610`, product "AB13X USB Audio", plus a HID consumer-control interface (unused). |
| Streams | Output endpoint `0x03` (interface 1, alt 1) and input endpoint `0x83` (interface 2, alt 1), isochronous, synchronous, 1 ms packets, max packet 384 B. Both **stereo 16-bit 48 kHz** (output also offers 8 kHz). Sample rate set with UAC1 `SET_CUR` on the endpoint (accepted). |
| PTT | **No host-controllable PTT.** The cable's Auto-PTT circuit keys the radio when it detects audio on its output, with a physical sensitivity dial and a PTT LED. Wiring is understood to follow the two-pin plug convention (separate mic-audio and PTT contacts), but the vendor gives no pinout. |
| Android routing | Android treats the cable as a USB headset and routes the whole phone's audio to it. Because audio keys the radio, any notification would transmit. See section 5. |
| Hold time | PTT holds roughly 0.2–0.4 s after audio stops (gaps of 100 and 200 ms did not drop the carrier, 300 ms borderline, ≥400 ms dropped it). |
| Speech chop | Natural pauses between words exceed the hold time, so plain speech chops. Fixed by a continuous keep-alive tone (next row). |
| Keep-alive tone | A bare 18 kHz tone keys the radio **by itself** and holds it for the whole duration with nothing audible on air (the radio's mic path removes it). Keys from cold at 2 % of full scale and above, not at 1 % and below (bursts at 10/5/3/2/1/0.5/0.25 %). |
| Receive | Clean 48 kHz capture, 5 s = exactly 960 000 B (no dropouts). Quiet floor about −68 dBFS; traffic about −25 to −45 dBFS. A −50 dBFS software squelch opened and closed correctly on real traffic. |
| Transmit | Beep + spoken ID through the XV-owned stream keyed the radio and was received. Output at peak 65 % with speech rate 0.7 was clear. |
| Reviewer reports | The cable can pick up RF from the radio/antenna and hold PTT on; ferrite bead or distance fixes it. Not yet reproduced here. |

## 5. USB layer: exclusive ownership

Goal: the cable belongs to XV alone. The rest of the phone's audio (music,
calls, notifications, the Bluetooth speaker mic) must behave normally, and no
non-bridge sound can ever reach the radio.

Normal Android APIs cannot do this: a USB audio device becomes the system
route for every app, and `setPreferredDevice` only steers a single app's own
streams. The design therefore **does not use Android's audio stack for the
cable**:

1. Request USB permission for the device (`UsbManager`, device filter on
   VID/PID so the system can offer a default).
2. `claimInterface(..., force = true)` on the audio interfaces. This detaches
   the kernel audio driver, so Android has no audio device to route to
   (verified: no ALSA card remains, `AudioManager` sees no USB device).
3. Set the sample rate and alternate settings through the connection.
4. Stream isochronous packets with `usbfs` ioctls from native code, using the
   file descriptor of the `UsbDeviceConnection`. Java's USB API cannot do
   isochronous transfers, so this is the first native (NDK) code in XV.

**Required one-time setup:** with the cable plugged in normally, Android's
audio policy keeps a dead "USB headset" route and sends phone audio into it
(the phone goes silent). Turning on Developer options → **Disable USB audio
routing** (`Settings.Secure.usb_audio_automatic_routing_disabled = 1`)
**before the cable is first plugged in** removes the route entirely
(measured: 0 of 28 streams routed to USB with it on, 23 of 28 with it off).
XV can read this setting and must show a blocking setup warning when it is
off.

Consequences to plan for:

- **Native code in the build.** CMake + NDK in the Gradle build; link with
  16 KB page alignment (Play requirement for current targetSdk); confirm the
  TAK.gov third-party build pipeline accepts native sources. The spike builds
  with NDK 27.
- **Licensing.** Do not bundle libusb (LGPL). The needed `usbfs` isochronous
  code is small and is written in-house (Apache-2.0); libusb's unrooted-Android
  example is only a reference.
- **Fail silent.** If XV crashes the cable goes quiet; it cannot fall back to
  system audio. On unplug: stop the bridge cleanly and show "bridge offline".
- **Permission/process.** USB permission is per package. Confirm the prompt
  and takeover work from the plugin's service process inside ATAK (the spike
  was a standalone app). First task of the build.

## 6. Receive path

1. Isochronous capture, channel 0 → mono 16-bit.
2. **Squelch**: open when level exceeds floor + margin (spike: floor −68 dBFS,
   threshold −50 dBFS), close after a hang of at least 400 ms. Prefer an
   adaptive floor so a different radio/volume still works.
3. While open: **local monitor** (radio audio on the control operator's
   normal phone audio route, speaker or Bluetooth, no server needed) and
   Opus-encode to the Radio channel.
4. Ignore capture while keyed plus the release deadtime (section 7), so the
   bridge never relays its own transmission or a speaker-line sidetone.
5. The control operator's own voice sessions ignore audio from the bridge's
   own session (`MumbleTransport.setBridgeSessionId`) so nothing plays twice.
6. **Audio route:** the local monitor uses the same playback path and device
   as channel audio. With no Bluetooth device, Android sends
   voice-communication audio to the earpiece, so the speaker route is
   re-applied at the start of a monitor burst, as it is for PTT.
7. **Mixing:** XV's playback has no mixer (frames from different talkers
   interleave in arrival order). Radio audio arriving together with channel
   audio still needs a mixer or a priority rule; open item.

### Receive and transmit DSP

The platform noise suppressor and AGC attach only to an `AudioRecord`, which
the cable does not use (section 5), so the bridge does its own conditioning
in software (`RadioDsp.kt`, `SpectralDenoiser.kt`), treating the radio like a
phone call:

- **Receive:** 300 Hz high-pass and 3.4 kHz low-pass (voice band), spectral
  noise reduction (512-point FFT, noise floor learned from frames without
  speech, so it tracks the hiss even while the squelch is closed), automatic
  gain (evens out weak and strong stations, holds in near silence, only while
  the squelch is open), soft clip, then the receive level. Noise reduction and
  auto gain are switches, both on by default.
- **Transmit:** 300 Hz high-pass, then the transmit drive level (default
  65 %), on top of the keep-alive tone.
- Levels and switches live in the setup's Advanced audio page and reach the
  service through `IXvVoice.radioBridgeSetLevels` (AIDL API 8); they are
  replayed after the service rebinds.

## 7. Transmit path (keyer)

Because PTT is audio-triggered, the bridge generates its own PTT line:

1. **Key**: start the 18 kHz keep-alive tone at about 6 % of full scale
   (3× the 2 % threshold; to be confirmed at that level).
2. **Pre-roll**: 300–500 ms of tone alone so the radio is fully up before the
   first syllable (the spike used 500 ms).
3. **Speech**: decoded Opus mixed on top of the continuous tone. Peak about
   65 % of full scale; a limiter protects against over-deviation.
4. **Release**: tone stops after the last frame plus a short tail. Treat the
   radio as keyed for a further **400 ms** (the measured hold time) before
   receive or the next transmission is considered.
5. Gating before step 1: the service profile permits transmitting, the
   squelch is closed (no keying over incoming traffic), the sender is
   authorized by the server (section 8), and the transmit time-out has not
   been exceeded.
6. **Time-out timer**: hard cap per transmission, after which the tone stops
   regardless of input. Default 60 s; the operator picks 30, 60, 90, 120 or
   180 s in setup (radio traffic runs longer than voice chat).
7. **Station ID**: where the service profile requires it, the bridge should
   insert a spoken or Morse ID using the configured callsign at the required
   interval and at the end of a transmission (section 9). The interval logic
   exists (`StationIdTimer`) but the ID audio is **not implemented yet**; until
   it is, the control operator identifies manually. The callsign is operator
   configuration and is never stored in the repository.

All system sounds are impossible on the cable because XV owns it exclusively
(section 5), so nothing but this keyer can key the radio.

## 8. Identity and server-side control

The server is organized by event (for example an event folder with Operations
and Support channels and sometimes a radio-backed support channel). The Radio
channel lives under the event and is created by the server operator. The
bridge is a **client node**, identified by its connection, not by channel
path.

- **Username:** `<callsign>---<installId>B1`, following the existing
  `…VS1`/`…VS2` pattern, so server tooling can match a bridge by suffix and
  XV can render it as a bridge. Default `B1`.
- **Metadata:** the Mumble **user comment** (persistent while connected and
  readable by server tooling) carries a machine-readable line, for example:
  `xv-bridge/1 id=B1 svc=P97 mode=TX ctl=<callsign> ident=10m`.
  A whisper is not used: it is transient and a server component that starts
  later would miss it.
- **Verification is the server operator's job.** The suffix and comment are
  self-asserted; the proof is the client certificate, which belongs to a real
  person. Server tooling should confirm the certificate is allowed to run a
  bridge, then apply Mumble ACLs to the Radio channel: *Enter/Listen* controls
  who can access it and *Speak* controls who may cause RF transmission (the
  server stops unauthorized audio before it reaches the bridge).
- XV's existing listen-only handling (`AclReconnectDecision`) means a member
  without Speak sees a listen-only Radio channel.
- The bridge also enforces its own configured mode (receive only, or
  authorized channel users) regardless of server permissions.

## 8a. Access control and containment

Keying an RF transmitter is a regulated act, and the radio channel's audio is
broadcast over the air. So two things must hold: only authorised people can
put audio into the radio channel, and the bridge can never be talked into
serving a different audience than the one intended. The split:

**The server decides who.** XV does not and cannot enforce who may speak:
the bridge only ever hears what the server delivers to its channel.

- Radio channel ACL: deny Enter, Speak, Whisper and Listen to everyone; grant
  them to an authorised group (operations / ham-licensed operators) and to the
  bridge account. Leave Move and Link-channel to administrators only.
- The bridge connects as its own account (suffix `B1`); put it in the group
  above. Tag-based rules may key off the `xv-bridge/1` comment for display and
  discovery, but **never for authorisation**: the comment is self-asserted by
  any client.
- No channel links on the radio channel (a link would carry RF audio, and
  channel audio toward the radio, beyond its ACL). Deny Whisper on the root so
  nobody can whisper into it from outside.
- Root-level Move permission only for admins; the bridge account itself must
  not be able to move other users.

**The app stays out of the way.** `BridgeContainment` only makes sure the
bridge never relays while it is somewhere it should not be:

- The bridge session must be in the configured radio channel, compared by
  server channel ID, never by name. If it is moved out (admin move, server
  event), both directions go quiet and it rejoins on its own; no operator
  action, no lockout.
- An unresolved radio channel or a lost connection is also quiet.
- Only ordinary channel talk (voice target 0) can key the radio: whispers and
  shouts addressed to the bridge are ignored.
- On the bridge phone the radio channel is pinned to channel 1 or 2
  (section 2), so the operator hears the radio net locally and nothing can
  quietly retarget it.

Channel links and similar audience widening are prevented by the server
configuration above, not policed by the app.

Control-operator rules (who may key) are layered on top of this and never
replace the server ACL.

## 9. Radio services and defaults

Service codes are the FCC 47 CFR part (with subpart where one part covers
several services). Defaults are conservative; **the rules below must be
verified against the current CFR before shipping** and are not legal advice.
The attached radio is assumed to be type-certified for its service.

| Code | Service | Default transmit | Notes |
|---|---|---|---|
| `P97` | Amateur | Authorized members | Callsign required; station ID at intervals and at end; remote members are third-party traffic under a control operator. |
| `P90` | Commercial / business / public safety | As licensed | ID and operating rules per the license. |
| `P80` | Marine | Receive only | Use ashore is restricted. |
| `P95E` | GMRS | Receive only | Rules restrict connecting to other networks; internet-linked remote TX is disputed. The operator may enable transmit and is shown the caution. |
| `P95B` | FRS | Receive only | Same caution. |
| `P95J` | MURS | Receive only | Same caution. |
| `P95D` | CB | Receive only | Same caution. |
| `P87` | Aviation | Receive only | Listening only. |

Transmit modes: **Receive only** and **Authorized channel users**
(the server's permissions decide who may speak). A "control operator only"
mode was dropped: the engine could not tell the operator from anyone else, and
the radio can be driven remotely from another device anyway. Services whose
rules restrict network-linked transmit default to receive only.

## 10. Control operator experience

- One setup flow on the bridge phone (section 11), then a single on/off for
  the bridge.
- Status the operator can see at a glance: bridge on/off, USB cable present,
  server connected, squelch open, keyed, time-out remaining, last ID.
- The pinned channel (1 or 2) shows the Radio channel while running; the
  displaced channel is restored when stopped.
- Other XV users see the bridge's status (service, net, link state) through
  the `__xv_radio` CoT detail; the Mumble user comment carries the same
  metadata for server tooling.
- Anything denied (receive-only profile, busy channel, unauthorized speaker)
  gives immediate on-screen and audible feedback.
- Setup text and in-app strings stay short; field detail lives in the guide.

## 11. Setup flow and operator guide

The Radio tab in XV settings is a summary (bridge switch, status, a one-line
summary of the configuration, **Set up radio** and **Advanced audio**). Setup
is a full-screen guided flow (`xv_radio_setup.xml`,
`XvDropDownReceiver.showRadioSetup`); each step says what is missing before
**Next** is allowed:

1. **Connect the radio.** Live checks, refreshed every 1.5 s: cable found,
   and Disable USB audio routing on (with a button that opens Developer
   options). Accept the USB permission prompt with "always".
2. **Radio.** Radio service (sets the transmit default and caution),
   classifier, and the operator's call sign where the service needs one.
3. **Channel.** The radio net (RF side: name, frequency or channel, tone;
   informational, XV does not program the radio), the server channel picked
   from the server's channel list (never typed), and which voice channel on
   this phone carries it (channel 1 or 2).
4. **Transmit.** Who can transmit (receive only, or authorized channel users,
   limited by the service) and the longest transmission.
5. **Advanced audio** (optional, reachable directly from the Radio tab):
   noise reduction, auto gain, receive level, transmit drive.

**Finish** turns the bridge on when nothing blocks it. Still to write for the
operator guide: cable sensitivity dial position, radio squelch and volume,
keeping the cable away from the antenna (ferrite if needed), a receive and
keyed transmit test, and placement (edge of coverage or high ground with a
solid data link).

## 12. Phases

| Phase | Scope |
|---|---|
| 0 (done) | Hardware spike: exclusive USB, RX, TX, keep-alive PTT, measurements. |
| 1 (done) | Native USB driver in the voice service process, bridge Mumble session (`…B1`), receive with local monitor, squelch, channel pin, setup warning for the USB routing setting. |
| 2 (done except station ID audio) | Keyer, busy lockout, time-out, service profiles, transmit modes, identity/comment publishing, CoT status, receive/transmit DSP. |
| 3 (in progress) | Guided setup (done); operator guide, live end-to-end validation, README hardware-tested update, troubleshooting (open). |
| Next | BTECH UV Pro class radios with full radio control (channel, frequency, power) mirrored to ATAK over CoT, behind the existing `RadioInterface` seam. |
| Later | Local direct TX path when the server is down; mesh fallback for the Radio channel; other interface cables; audio mixer for radio plus channel audio. |

## 13. Remaining tests

- RF near the cable: transmit with the cable beside the radio and antenna.
- Radio speaker line while keyed (sidetone / muting).
- Screen-off soak: one hour of monitor with battery measurement and Doze.
- End-to-end receive and keyed transmit through the plugin with a live
  radio and a real server radio channel.
- Audibility of the receive DSP (noise reduction, auto gain) on real traffic.
- Dial position sweep: thresholds and hold time versus dial setting.
- Keep-alive level confirmed at the planned value (6 %) and a second radio/cable.

## 14. Open questions

- Dial position used for the spike, and its effect on threshold and hold time.
- Whether to key from a different tone (or two tones) if the 18 kHz
  keep-alive proves to leak on other radios.
- Whether the bridge needs its own mesh fallback in a later phase.
- Exact per-service transmit time-outs and ID intervals once the rules are
  verified.
