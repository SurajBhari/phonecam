# PhoneCam

Use your Android phone's cameras as a Windows webcam over Wi-Fi.

- `dist/PhoneCam.apk`: install on the phone.
- `dist/PhoneCam-Setup.exe`: install on the PC. Adds a webcam named **PhoneCam** that Zoom, Teams, Meet (in the browser), OBS, Discord and so on can pick.

## Use

1. Put the phone and PC on the same network.
2. Open PhoneCam on the phone (allow camera access).
3. Open PhoneCam on the PC. It finds the phone and connects by itself. No IP needed.
4. In your video app, pick the camera **PhoneCam**.

Everything is controllable from either side, and both stay in sync:

| | Controls |
|---|---|
| Camera | On/off, every lens (ultra-wide, wide, tele, front, plus the separate lenses inside multi-camera modules, labelled by 35mm-equivalent focal length) |
| Exposure | Brightness (EV), exposure lock, manual ISO + shutter |
| Focus | Continuous auto, manual distance, **tap / click on the preview to focus and meter on a person** |
| Color | White-balance presets |
| Light | Torch, low-light mode (lets the frame rate drop), anti-flicker 50/60 Hz |
| Video | 720p / 1080p, zoom, stabilization, mirror (PC) |

The red **On air** light (on both apps) means a video app is using the PhoneCam webcam right now.
While no phone is connected, or the camera is off, the webcam shows a plain black frame.
Only controls the selected lens supports are shown.

## Updates

Both apps check GitHub Releases on start. When a new version is out:
- **PC:** click *Update now* and it downloads `PhoneCam-Setup.exe` and opens the installer.
- **Phone:** tap *Update* and Android asks to install the new APK. The first time, Android asks you to allow PhoneCam to install apps, and Play Protect may offer a scan; choose *Install without scanning* or let it scan.

## How the PC finds the phone

These are tried in order, all automatically:
1. The phone announces itself every 2 s (UDP broadcast, port 5759).
2. The PC sends a broadcast probe (UDP 5758) and the phone answers.
3. If nothing answers for 15 s, the PC probes every address in its /24 subnet one by one. This still works on routers that drop broadcasts.
4. The PC remembers the last phone and retries it directly (backoff 2 s up to 30 s).

The IP box is only a last resort, for example when the phone is on a different subnet. You only need it once, because the PC remembers the phone.

## Recovering from drops

- PC: reconnects automatically after any drop. A link silent for 6 s counts as dead, since the phone sends a keep-alive every second. If frames stall for 5 s it asks the phone to restart the camera, and after 15 s it reconnects.
- Phone: camera errors (for example another app taking the camera) are retried every 3 s. The server, discovery and beacon loops restart themselves after network errors. Streaming runs in a foreground service, so it keeps going with the screen off.

## Ports

TCP 5757 (video + control), UDP 5758 (probe), UDP 5759 (beacon). The installer adds a firewall rule for PhoneCam.exe.

## Build

- APK: `bash android/build_apk.sh` (JDK 17+, Android build-tools 36, platform android-35; no Gradle). Signed with `android/phonecam.keystore`. Keep that file, or phones will refuse updates over the installed app.
- Windows: `bash windows/build_windows.sh` (Python with pillow + pywebview + pyinstaller, Inno Setup 6). The UI is HTML in a WebView2 window; the installer adds the WebView2 runtime on the rare PCs without it.
- Version: `windows/phonecam/__init__.py` and `VERSION_NAME`/`VERSION_CODE` in `android/build_apk.sh`. Tag releases `vX.Y.Z` with the APK and `PhoneCam-Setup.exe` attached, because the updaters look for those files.
- Logo: `python assets/make_logo.py` regenerates every icon from one drawing.

Tests (run from `windows/`, with the phone app running; for the emulator first run `adb forward tcp:5757 tcp:5757`):
- `python -m tools.test_link [phone-ip] [--watch]` checks state, frames, keep-alive, toggles from both sides, and every camera control.
- `python -m tools.test_vcam` checks the shared-memory protocol used to feed the webcam driver.

## Credits

The webcam driver is the UnityCapture DirectShow filter (MIT, Bernhard Schelling), registered under the name "PhoneCam". See `windows/driver/UnityCapture-LICENSE.txt`.

Limit: the driver is a DirectShow webcam. It works in nearly all desktop and browser apps on Windows 10/11, but not in apps that only use Media Foundation, such as the built-in Windows Camera app.
