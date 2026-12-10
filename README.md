# Donner Go Control

Android app to control a **Donner Go** guitar amp over Bluetooth LE. It works on
Android 11, where the official Donner Go app (v1.21) loops on the Android 12+
Bluetooth permission request and never finds the amp.

Port of the Windows program *Donner Go PC* (Python/tkinter + bleak), which is in [`pc/`](pc/).

## Features
Presets (load, save, rename, reset), Amp model + knobs, Modulation
(Chorus/Flanger/Phaser/Tremolo/Wah), 7-band EQ, Delay, Reverb, Noise gate,
Pitch shifter, AUX input channel.

## Protocol
- BLE name `DONNER GO APP`, service `FFF0`, write `FFF3` (write without response), notify `FFF2`.
- Command: `FE 0D <group> <param> <sub> <value> 00 00 00 FF`.
- Handshake `FE 0D AB "Guitar" FF` is required; the amp answers with settings dump packets `BB`..`C0` (16 bytes).
- Wah knobs use subs 0/2/3; the other modulation modes use 0/1/2.
- The amp accepts one BLE connection at a time.

## Build (Windows, no Gradle)
Needs JDK 17 and Android SDK `platforms;android-34` + `build-tools;34.0.0`
(paths are set at the top of `build.sh`). From Git Bash:

```
sh build.sh            # builds DonnerGoControl.apk
sh build.sh install    # builds and installs over USB (adb)
```

`build.sh` creates `debug.keystore` on first run. Keep it: updates only install
over the existing app when signed with the same key.

Android 11 needs location permission and Location switched on to scan for Bluetooth devices.
