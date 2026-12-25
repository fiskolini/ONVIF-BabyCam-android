<p align="center">
  <img src="docs/head.png" alt="BabyCam — local baby monitor for SONOFF CAM-PT2" width="100%">
</p>

# BabyCam

A small Android app that uses a SONOFF CAM-PT2 as a baby monitor over the local network, without the eWeLink cloud. One APK runs on Android 6 through 16+ (minSdk 23, targetSdk 30), on old and new phones alike.

| Feature | How |
|---|---|
| Multiple cameras | Up to 4. Sound from every camera plays at the same time. Chips on top switch the camera on screen (or swipe the video); the grid button shows all cameras at once, each with its own mute. |
| Live video | RTSP (H.264), hardware decoding |
| Sound | RTSP audio (G.711 / AAC / L16), with a volume boost and a sound-level meter |
| **Sound with the screen locked** | Foreground service with wake lock and Wi-Fi lock. Audio keeps playing when the screen is locked or the app is in the background. Video decoding pauses until you return. |
| Zoom | Pinch to zoom (up to 6×), drag to move around, double-tap to zoom in / reset. Single tap hides the controls. |
| Pan / tilt | ONVIF PTZ: hold an arrow to move, ⌂ = home, "Positions…" = saved presets |
| Night vision | ONVIF Imaging IR-cut filter: Auto / Night (IR) / Day (colour), with a PTZ IR-lamp fallback |
| Talk | Hold to talk over the ONVIF backchannel. On cameras without one (like the CAM-PT2 today), the button hands over to eWeLink (see below). |
| Safety | Beeps on the alarm channel if any camera has been unreachable for more than 20 s. Reconnects automatically. The notification shows which cameras are offline. |

## Screenshots

<p align="center">
  <img src="docs/screen-portrait.png" alt="One camera selected: camera chips on top, live video, sound, talk and night vision buttons, and the pan/tilt pad" width="280">
  &nbsp;&nbsp;
  <img src="docs/screen-grid.png" alt="Grid view: four cameras at once, each with its own mute button and sound meter" width="280">
</p>
<p align="center">
  <img src="docs/screen-landscape.png" alt="Landscape: live video on the left, pan/tilt pad and buttons in a scrolling column on the right" width="600">
</p>
<p align="center"><em>Mockups of the app's screens, with illustrated camera pictures.</em></p>

## Setup

1. In **eWeLink**: camera → Settings → More settings → **ONVIF/RTSP** → enable it. Note the IP, ONVIF port, username and password. The camera needs firmware ≥ 1.0.5. It's best to give the camera a fixed IP (DHCP reservation) in your router.
2. On the phone, allow installing from unknown sources and install `BabyCam.apk`.
3. Open BabyCam → Settings → **Add camera** → **Find camera on Wi-Fi** (or type the IP) → fill in user/password → **Test & auto-detect**.
   The test log shows what the camera supports: PTZ, night-mode control and talk-back.
4. **Allow running in background (battery)** → Allow. Then **Save & connect**.
5. Lock the phone. Audio keeps playing. The notification has Mute and Stop buttons.

To add more cameras (up to 4), open Settings → **Add camera** and repeat step 3. Give each one a name, like "Nursery".

Tips: keep the phone plugged in. With several cameras, set them to "Low" stream quality if the grid view stutters: older phones can't decode several HD streams at once. Use "Low" stream quality if you mostly listen, because it uses less Wi-Fi and CPU. Volume keys control the playback volume.

## New phones (Android 12–16)

- On first launch, allow **notifications**. The "listening" notification is what keeps audio alive in the background.
- Settings → Apps → BabyCam → Battery → **Unrestricted**. The in-app "Allow running in background" button does the same thing.
- Some brands (Samsung, Xiaomi, Huawei…) add their own app killers. Also add BabyCam to "Never sleeping apps" (Samsung) or turn on "Autostart" (Xiaomi).
- Android may show a one-time "built for an older version of Android" note. Tap OK.

## Known limits

- **Talk**: the CAM-PT2 firmware only offers two-way audio inside eWeLink (proprietary, cloud/P2P), not over ONVIF. BabyCam detects this. The Talk button then opens eWeLink, mutes BabyCam while you're there (to avoid echo) and unmutes when you return. If a future firmware adds the ONVIF backchannel, run Test & auto-detect again and built-in talk turns back on.
- **Night vision / white light**: the app sets the IR-cut mode over ONVIF. If the firmware ignores the Imaging service, the test log will say so. The white "full-colour" lights are not exposed over ONVIF.
- The app is LAN-only by design. For access from outside the home, use your VPN (e.g. Tailscale) to reach the camera IP.

## Building

The build uses no Gradle and no external libraries. Only the Android SDK command-line tools are needed:

```bash
# Ubuntu/Debian
sudo apt install openjdk-17-jdk android-sdk-platform-23 android-sdk-build-tools dalvik-exchange apksigner zip
./build.sh            # -> BabyCam.apk
```

With a regular Android SDK, set `ANDROID_JAR=$ANDROID_HOME/platforms/android-XX/android.jar` and make sure `aapt2`, `d8`, `zipalign` and `apksigner` from build-tools are on your PATH.
`babycam.keystore` (password `babycam`) signs the APK. Keep it so that future builds install as upgrades.

## Code map

- `RtspClient` – RTSP over TCP, Digest/Basic auth, SDP, keep-alive, ONVIF backchannel
- `VideoDecoder` – H.264 RTP depacketizer (single/STAP-A/FU-A) → MediaCodec → Surface
- `AudioPlayer` – G.711/AAC/L16 → AudioTrack, gain, level meter, latency cap
- `Talkback` – mic → G.711 → RTP backchannel
- `Onvif` – SOAP client (WS-Security digest + HTTP digest), PTZ, presets, imaging, WS-Discovery
- `CameraSession` – one camera's connection: reconnect/backoff, decoder, audio, ONVIF, talk
- `StreamService` – foreground service holding up to 4 `CameraSession`s, watchdog alarm, notification
- `MainActivity` / `SettingsActivity` – UI, built in code
