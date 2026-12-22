# Wrist Trackpad

Use a Wear OS watch as a trackpad for a Linux, Windows or Mac computer.

- **Slide** moves the pointer, **tap** clicks, the **crown** scrolls.
- **Two-finger tap** or **long press** right-clicks.
- **Tap, then touch again and slide** drags. To drag further than the screen allows, lift and
  put the finger back within a third of a second. Tap to drop at once.
- **Tap the top of the screen** for the menu: switch route, double-tap time, pair again, close.
  Shorter times make single clicks quicker; longer ones make double-taps and drags easier to start.
- The top line shows the round-trip time and jitter to the computer.

## Set up the computer

Get the code (`git clone`, or Code > Download ZIP) and put it somewhere permanent, because
the daemon runs from that folder.

### Linux

1. Allow the ports from your own network only (example for ufw; use your subnet):

       sudo ufw allow from 192.168.1.0/24 to any port 47800
       sudo ufw allow from 192.168.1.0/24 to any port 47801 proto tcp

2. Install and start the service: `daemon/install.sh`
3. Pair: `python3 daemon/wrist_trackpad.py pair`

Needs Python 3.9+, `python3-cryptography` (pairing only) and `avahi-utils` (discovery only).
To uninstall: `systemctl --user disable --now wrist-trackpad` and delete
`~/.config/systemd/user/wrist-trackpad.service`.

### Windows 10 and 11

1. Install [Python](https://www.python.org/downloads/) 3.9 or later.
2. In the `daemon` folder, run `powershell -ExecutionPolicy Bypass -File install.ps1`. Windows asks
   for administrator approval once, to let the watch through the firewall on private networks.
3. Pair with the command the installer prints.

The pointer cannot be controlled while an administrator prompt or the lock screen is showing, or
over programs running as administrator. To uninstall, run the same command with `-Uninstall`.

### macOS

1. Run `daemon/install.sh`. It needs Python 3.9 or later; Apple's own comes with
   `xcode-select --install`.
2. Allow Python under System Settings > Privacy & Security > Accessibility, and allow it to find
   devices on the local network if asked.
3. Pair with the command the installer prints.

macOS support is checked by automated tests but has not been used with a watch yet. To uninstall:
`launchctl bootout gui/$(id -u)/io.github.nfsp-ta.wrist-trackpad`, then delete that `.plist` from
`~/Library/LaunchAgents` and `~/Library/Application Support/wrist-trackpad`.

### Pairing and paired watches

While `pair` runs, choose the computer on the watch and check that both show the same code. Port
47801 is only open during pairing. A watch remembers one computer at a time.

`wrist_trackpad.py devices` lists paired watches and `forget ID` removes one immediately.
`serve --dry-run` prints events instead of moving the pointer. Pairing keys are kept in
`~/.config/wrist-trackpad`, or `%APPDATA%\wrist-trackpad` on Windows.

### uinput permission (Linux)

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
