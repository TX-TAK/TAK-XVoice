# Bluetooth handheld bridge (BTECH UV-PRO class) — design notes

**Status: started, not built against the ATAK SDK, not tested on a radio.**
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
| `radio/bt/SbcCodec.kt` | SBC codec interface; native implementation still to add |
| `radio/bt/LinearResampler.kt` | 48 kHz bridge audio to and from the radio's 32 kHz |
| `radio/bt/BtRadioLink.kt`, `AndroidRfcommLink.kt` | The socket, abstracted for tests |
| `radio/bt/BenshiBtRadio.kt` | The `RadioInterface`: drops audio unless keyed, paces transmit, un-keys on close |
| `radio/RadioBridgeEngine.kt` | Keys PTT-capable radios directly, without the tone |

## Next steps

1. Native SBC encoder and decoder (licence must fit Apache-2.0).
2. On a real UV-PRO: list its SDP service UUIDs, find the audio channel,
   confirm framing, SBC parameters and that `0x01` un-keys.
3. Concurrency tests with BTECH's app connected: BLE only, Classic only,
   both.
4. Read-only frequency over the command channel, into the CoT status.
5. Radio choice in the bridge setup (`RadioBridgeHost` only knows the
   cable today).
6. UV-50PRO: same tests.
