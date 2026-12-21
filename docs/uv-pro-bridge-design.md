# Bluetooth handheld bridge (BTECH UV-PRO class) — design notes

**Status: started, not built against the ATAK SDK, not tested on a radio.**
The transmit chain was checked end to end off-device (below).
Branch `feat/uv-pro-bt-bridge`. This is the second `RadioInterface`
foreseen in [the radio bridge design](radio-bridge-design.md): a handheld
that XV reaches over Bluetooth instead of a USB audio cable.

## Why a second interface

The USB cable (BTECH APRS-K1 Pro) is a class-compliant USB audio device
("AB13X USB Audio") whose PTT is triggered by audio. XV already drives it
with its own in-process USB audio driver (`radio/usb`), so Android's audio
stack never plays into it once XV holds it. Two limits of that hardware
remain, and no app-side driver can remove them:

- At plug-in the kernel binds its USB audio driver and Android starts
  routing sound to the cable (about 50 ms) before any app is told the
  device exists (about 140 ms from cold, measured on an emulator). Whatever
  plays in that window reaches the cable, and the cable keys the radio on
  any audio.
- While XV holds the cable, Android still considers the USB route current
  for some streams (notifications, calls), which go silent.

A radio with its own PTT command avoids both: nothing reaches the
transmitter unless XV asks, and no Android audio route is involved.

## Scope

In scope:

- Receive and transmit audio over the radio's Bluetooth audio channel,
  with explicit PTT (`RadioCapability.PTT_CONTROL`). The bridge engine keys
  such a radio with `setKeyed` for the span the keep-alive tone would have
  covered, and sends no tone.
- Reading (never writing) what the radio is tuned to, so the bridge can
  publish frequency in its CoT status and the server side can gate access
  by band (for example amateur frequencies to licensed members). Not yet
  implemented.
- The radio's KISS TNC, framed by `KissFrames`. What XV does with TNC
  traffic is not decided yet.

Out of scope: programming channels, tones, power or any other setting.
BTECH's own app and existing programming tools keep that job.

## Protocol (unofficial)

Benshi-family radios (BTECH UV-PRO; reportedly also VR-N76, GA-5WB and
similar) expose, over Bluetooth Classic RFCOMM:

- an **audio channel**: messages framed as `0x7E <escaped body> 0x7E`
  (`0x7D` escape, xor `0x20`); body type `0x00` carries SBC audio
  (sending it keys the radio), `0x01` ends the transmission, `0x02` is an
  acknowledgement. SBC at 32 kHz mono, transmit with 8 subbands, 16 blocks,
  bitpool 16;
- a **command channel** (GAIA-framed), also offered over BLE GATT;
- a **KISS TNC** serial port once "KISS TNC" is on in the radio's
  settings (the path BTECH documents for Winlink).

All of this comes from the open-source benlink project (Apache-2.0,
version 0.1.1), not vendor documentation; see NOTICE.

## Sharing the radio with BTECH's app

Open until tested on a radio. What is known:

- BTECH's own Winlink guide says only one program may hold the Bluetooth
  serial (TNC) link, and its programmer app should not stay connected.
- One phone has one Classic link to the radio; separate RFCOMM channels
  (audio, command, TNC) can be open at once on that link, but each channel
  normally takes one client. Two apps cannot both hold the audio channel.
- BLE GATT is a separate link. On Android several apps can be GATT clients
  of the same device at once, so a read-only status reader over BLE is the
  likeliest way to coexist with BTECH's app, if the app uses BLE.
- benlink reports that TNC sends fail unless the audio channel is open, so
  the channels are not fully independent.

## Code on the branch

| File | What it does |
|---|---|
| `radio/bt/BenshiAudioFrames.kt` | Audio channel framing, encoder and streaming decoder |
| `radio/bt/KissFrames.kt` | KISS framing, encoder and streaming decoder |
| `radio/bt/SbcCodec.kt`, `NativeSbcCodec.kt`, `cpp/xvsbc.c` | SBC codec: Google's libsbc (Apache-2.0), vendored in `cpp/third_party/libsbc` |
| `radio/bt/LinearResampler.kt` | 48 kHz bridge audio to and from the radio's 32 kHz |
| `radio/bt/BtRadioLink.kt`, `AndroidRfcommLink.kt` | The socket, abstracted for tests |
| `radio/bt/BenshiBtRadio.kt` | The `RadioInterface`: drops audio unless keyed, paces transmit, un-keys on close |
| `radio/RadioBridgeEngine.kt` | Keys PTT-capable radios directly, without the tone |

## Off-device check (December 2026)

Built the native codec for a Linux host and ran it from the JVM: a 1 kHz
tone at 48 kHz went through `BenshiBtRadio` (resample, libsbc, framing)
and the resulting stream, unframed, was decoded by ffmpeg's independent
SBC decoder as a 1 kHz tone at the right level (39 dB SNR). ffmpeg's
encoder output decoded through `NativeSbcCodec` at 62 dB SNR. Frames are
40 bytes (32 kHz mono, 8 subbands, 16 blocks, bitpool 16), 248 messages
per second of audio. This proves the codec and framing agree with
benlink's description, not that the radio accepts them.

## Why not the radio's Bluetooth speaker-mic profile

The radio pairs with Bluetooth speaker mics, where the radio is the
audio gateway and the mic is the hands-free unit. A phone app cannot play
the hands-free role on stock Android (that profile role is system-only
and off on phones), so the bridge uses the radio's own audio channel.

## What the radio reports

The command channel exposes, per memory channel: receive and transmit
frequency, modulation, CTCSS/DCS tones, power, bandwidth and a 10-character
name; the radio status gives the current channel; the APRS beacon settings
hold a 6-character callsign. Channel and status changes arrive as events.
These map onto `RadioSettingsSnapshot` (frequency, tone, channel label,
power, bandwidth), so the bridge's CoT fields entered by hand today could
be filled from the radio, read-only.

## Next steps

1. Build with the ATAK SDK and the pinned NDK (the three gates); this
   branch has only been compiled off-device.
2. On a real UV-PRO: list its SDP service UUIDs, find the audio channel,
   confirm framing, SBC parameters and that `0x01` un-keys.
3. Concurrency tests with BTECH's app connected: BLE only, Classic only,
   both.
4. Read-only frequency over the command channel, into the CoT status.
5. Radio choice in the bridge setup (`RadioBridgeHost` only knows the
   cable today).
6. UV-50PRO: same tests.
