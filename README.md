# Box to RDP

**Turn an inexpensive Android TV box into a Remote Desktop thin client.**

Box to RDP connects to a Windows computer or terminal server over RDP and aims to feel like
Windows' own `mstsc`: plug a monitor, a keyboard and a mouse into the box and work in Windows.
The box uses little power, costs a fraction of a thin client, and can start straight into the
remote desktop when it is switched on.

[Türkçe](README.tr.md)

## Features

- **Windows keys work.** The Windows key, Alt+Tab and the F keys reach Windows, including on
  Google TV, which normally keeps them for itself.
- **Fast picture.** Built on [FreeRDP](https://www.freerdp.com/) 3. The screen is drawn from native
  code straight to the display.
- **USB sticks.** A stick plugged into the box shows up in Windows as `\\tsclient\USB`, and one
  plugged in during a session appears without reconnecting.
- **Sound** from Windows plays through the box (HDMI).
- **Your session stays.** If the network drops, the app reconnects on its own to the same Windows
  session. Leaving the app does not log you off: Windows keeps the session open until you return.
- **Starts with the box** (optional): pick a connection to open automatically when the box is
  switched on.
- **Connections and users.** Saved connections appear as tiles with a picture of the last screen.
  A user can be shared by several connections, so a changed Windows password is typed in only once.
  Connection templates hold your preferred settings. Passwords are encrypted with the Android
  Keystore.
- **Server certificates are checked.** On the first connection you confirm the server's
  fingerprint, as `mstsc` asks you to.
- **Desk or TV.** At a desk the menus are compact and work with keyboard and mouse. On a TV they
  are larger and work with the remote. Menu size is adjustable.
- **English and Turkish** user interface.

## What it does not do

- **Printers.** Add network printers directly in Windows. USB printers can be shared with
  [USB Nexus](https://github.com/inversa-bilisim/usb-nexus).
- **Smart cards and e-signature tokens.** Not redirected. These can also be shared with USB Nexus.
- **Other USB devices** (raw USB redirection) are not supported.
- **Clipboard, microphone, multiple monitors, RD Gateway.** Not supported in 1.0.
- **Writing to NTFS-formatted USB sticks.** On the test box, NTFS sticks are read-only. To write
  from Windows, format the stick as **exFAT** or FAT32. Other boxes may behave differently.
- The app is made for keyboard, mouse and remote. It runs on phones and tablets, but it is not
  designed for touch.

## Requirements

- Android 8.0 or newer, ARM (`armeabi-v7a` or `arm64-v8a`). A single APK covers both.
- An RDP server: Windows Pro / Enterprise / Server with Remote Desktop enabled, or a terminal
  server such as Thinstuff XP/VS Server. Network Level Authentication (the Windows default) is
  supported.
- A computer with [`adb`](https://developer.android.com/tools/releases/platform-tools) for
  installation and the one-time permissions below.
- Recommended: a keyboard and mouse, and a wired network connection.

**Tested on:** a Google TV box with an Amlogic S905X5M, Android 14 (32-bit). The 64-bit build has
not been tested on a device yet. Reports are welcome.

**Choosing a box:**
- Prefer one that runs 64-bit Android.
- Check that permissions granted with `adb` survive a reboot. Some boxes forget them.
- An Ethernet port helps.

## Installation

1. On the box, enable **Developer options** and **USB debugging**. On Google TV: Settings → System
   → About → click "Android TV OS build" seven times, then Settings → System → Developer options.
   Many boxes then accept `adb` over the network on port 5555. Some call the setting "Network
   debugging" or "Wireless debugging".
2. Download `BoxToRDP-<version>.apk` from [Releases](../../releases).
3. From your computer:

   ```
   adb connect <box IP address>:5555
   adb install -r BoxToRDP-<version>.apk
   ```

4. Grant the one-time permissions (next section), then open **Box to RDP** on the box.

Updates are installed the same way, with `adb install -r`. Connections and permissions are kept.

### One-time permissions

Android TV does not offer these permissions on screen, so they are given once with `adb`. The app
works without them, with less functionality.

```
# Windows key, Alt+Tab and F keys on Google TV
adb shell pm grant tr.inversa.boxtordp android.permission.WRITE_SECURE_SETTINGS

# Writing to USB sticks from Windows (reading works without it)
adb shell appops set tr.inversa.boxtordp MANAGE_EXTERNAL_STORAGE allow

# Starting with the box, on boxes that block it
adb shell appops set tr.inversa.boxtordp SYSTEM_ALERT_WINDOW allow
```

Grant these with `adb`, not from the box's settings screen: on some boxes, permissions granted on
screen are lost when the box restarts. After granting them, restart the app (or the box).

**About the first permission:** the Windows key and the F keys are captured by an accessibility
service. It runs only while a remote session is on screen and switches itself off when you leave
it, because an accessibility service left on disturbs the Google TV home screen. The permission
lets the app switch the service on and off by itself.

## Using it

- **First start:** choose **At a desk** or **On a TV**. You can change this later in Settings, and
  from the menu bar.
- **New connection:** enter the server address, choose the settings, and pick or enter the user.
  If no password is saved, it is asked for before connecting.
- **On a connection tile:** OK or click connects. Hold OK for one second, or use ⋮, to edit,
  duplicate, move or delete it, or to make it the connection that opens when the box starts.
- **In a session:** press **right Ctrl + right Shift** together, or the remote's **Menu** key, to
  open the session bar. It has Ctrl+Alt+Del, keyboard layout, settings, disconnect and close.
  Esc goes to Windows. The remote's Back key returns to Android, and the session stays open on the
  server.
- **Keyboard layout:** Windows applies the layout, chosen per connection: Turkish Q/F, English
  (US/UK), French, Belgian, German, Spanish or Italian. A new connection guesses it from the box's
  region.

## Server notes

- The default display mode (`progressive`) needs nothing on the server.
- H.264 modes (`avc420` / `avc444`) need two group policies on the server: Computer Configuration
  → Administrative Templates → Windows Components → Remote Desktop Services → Remote Desktop
  Session Host → Remote Session Environment:
  - "Prioritize H.264/AVC 444 graphics mode for Remote Desktop connections"
  - "Configure H.264/AVC hardware encoding for Remote Desktop connections"

  Whether they are faster depends on the box's hardware video decoder. On the test box,
  `progressive` was smoother.

## Building from source

Builds on Linux x86-64. Everything the build needs is downloaded into `toolchain/`; nothing is
installed system-wide.

```bash
./toolchain-setup.sh          # once: JDK 17, Android SDK + NDK, FreeRDP source (about 5 GB)
. ./env.sh
for abi in armeabi-v7a arm64-v8a; do
  native/build-native.sh $abi # OpenSSL + FreeRDP (takes a while; only when they change)
  native/build-jni.sh $abi    # the app's native library
done
./gradlew --no-daemon :app:assembleRelease
```

The APK is written to `app/build/outputs/apk/release/`. Without a signing key it is unsigned: sign
it with your own key (`apksigner`), or build `:app:assembleDebug` for a debug-signed one. An APK
signed with a different key cannot be installed over the official release. Uninstall the official
app first.

| Path | Contents |
|---|---|
| `app/` | Android app: Kotlin (`tr.inversa.boxtordp`) and the JNI bridge (`src/main/cpp/boxtordp.c`) |
| `native/build-native.sh` | Builds OpenSSL and FreeRDP for Android |
| `native/build-jni.sh` | Builds `libboxtordp.so` and collects the libraries into `app/src/main/jniLibs/` |
| `native/patches/` | Modified FreeRDP files copied over the FreeRDP source before building |
| `brand/` | Icon and banner sources |

Code comments sometimes refer to a design log (`TASARIM.md`) and to trial versions (0.xx). That
log is kept in the internal development repository and is not published.

## Contributing

Bug reports and suggestions are welcome in [Issues](../../issues). Please include the box model
and Android version. Contributions must be licensed compatibly with GPLv3. Code under GPLv2-only
cannot be accepted.

## License

Copyright (C) 2026 Inversa

Box to RDP is free software: you can redistribute it and/or modify it under the terms of the
**GNU General Public License, version 3 or (at your option) any later version**. See
[LICENSE](LICENSE). It comes with no warranty.

Third-party components (FreeRDP, WinPR and OpenSSL, all Apache 2.0) are listed in [NOTICE](NOTICE).

The name "Box to RDP" and its logo are not covered by the license. If you publish a fork, use a
different name and icon.
