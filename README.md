# Wrist Trackpad

Use a Wear OS watch as a trackpad for a Linux computer.

- **Slide** moves the pointer, **tap** clicks, the **crown** scrolls.
- **Two-finger tap** or **long press** right-clicks.
- **Tap, then touch again and slide** drags. To drag further than the screen allows, lift and
  put the finger back within a third of a second. Tap to drop at once.
- **Tap the top of the screen** for the menu: switch route, double-tap time, pair again, close.
  Shorter times make single clicks quicker; longer ones make double-taps and drags easier to start.
- The top line shows the round-trip time and jitter to the computer.

## Set up the computer

1. Allow the ports from your own network only (example for ufw; use your subnet):

       sudo ufw allow from 192.168.1.0/24 to any port 47800
       sudo ufw allow from 192.168.1.0/24 to any port 47801 proto tcp

2. Install and start the service: `daemon/install.sh`
3. Pair: `python3 daemon/wrist_trackpad.py pair`, choose the computer on the watch, and
   check that both show the same code. Port 47801 is only open while this runs.

`wrist_trackpad.py devices` lists paired watches and `forget ID` removes one immediately.
`serve --dry-run` prints events instead of moving the pointer.
Needs Python 3.10+, `python3-cryptography` (pairing only) and `avahi-utils` (discovery only).

To uninstall: `systemctl --user disable --now wrist-trackpad` and delete
`~/.config/systemd/user/wrist-trackpad.service` and `~/.config/wrist-trackpad`.

### uinput permission

The daemon needs write access to `/dev/uinput`. Steam's udev rules already grant it to the
logged-in user. Without them, create `/etc/udev/rules.d/60-wrist-trackpad.rules` containing

    KERNEL=="uinput", SUBSYSTEM=="misc", TAG+="uaccess", OPTIONS+="static_node=uinput"

and reboot.

## Install the watch app

Download the APK from the [latest release](https://github.com/nfsp-ta/wrist-trackpad/releases/latest),
turn on wireless debugging on the watch, `adb pair` and `adb connect` to it, then `adb install -r` the file.
It needs Wear OS 4 or later and has only been tried on a Pixel Watch 2.

## Build it yourself

    cd watch
    JAVA_HOME=/path/to/jdk-21 ./gradlew assembleRelease testDebugUnitTest
    adb install -r app/build/outputs/apk/release/app-release.apk

The unit tests include an end-to-end run of the app's protocol code against the real daemon.

## Tuning

Pointer speed is `Gestures.gain`, **Double-tap time** is in the watch menu, crown speed is `CROWN_GAIN` in `MainActivity.kt`.
The desktop's own mouse speed and acceleration settings apply on top.

## License

Copyright (C) 2026 nfsp-ta. Free software under the [GNU General Public License](LICENSE),
version 3 or (at your option) any later version. It comes with no warranty.
