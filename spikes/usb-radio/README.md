# USB radio spike (throwaway)

Standalone test app, **not part of the XV build** and excluded from the TPP
source archive. It proved the radio-bridge hardware path described in
[docs/radio-bridge-design.md](../../docs/radio-bridge-design.md): exclusive
ownership of a UAC1 USB audio cable, isochronous capture and playback from
native code, and keying an audio-triggered PTT cable with a keep-alive tone.

**Several actions key the connected radio** (`say`, `hold`, `gaps`, `levels`,
`tone`). Only run them with a radio on a frequency you are authorized to use,
with an antenna or dummy load attached, and with the operator present.

## Build

Needs the Android SDK with NDK (27.x) and CMake 3.22.1.

```sh
../../gradlew -p spikes/usb-radio :app:assembleDebug
```

## Use

Turn on Developer options → *Disable USB audio routing* before first
plugging the cable in, then plug it in and accept the USB prompt. Drive it
over adb (wireless debugging if the phone's only USB port holds the cable):

```sh
adb shell am start -n com.atakmap.android.xv.usbspike/.MainActivity --es action info
# claim | devices | record | monitor | tone | say | hold | gaps | levels | release
```

Extras: `secs`, `thr` (monitor squelch dBFS), `text` (say), `lead` (beep ms),
`rate` (TTS %), `peak` (speech peak %), `holdhz`, `holdpct`, `tail`, `gaps`
(comma list of ms), `levels` (comma list of %), `markers` (0/1).
Pass any callsign text at run time with `--es text`; never hard-code it.
Log tag: `USBRADIO`.
