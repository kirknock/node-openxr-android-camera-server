# XR Camera

An Android 12+ app that streams its camera as H.264 over Wi-Fi to an OpenXR app (the xrcam client; `PROTOCOL.md` names the clients). The phone runs the WebSocket **server**; the OpenXR app connects to it as the client. Connections are authenticated with a shared key and every record is encrypted (AES-256-GCM). The protocol is in `PROTOCOL.md`.

## Build

Open this folder in Android Studio, or:

```bash
./gradlew assembleDebug testDebugUnitTest      # app/build/outputs/apk/debug/xr-camera-<version>-<build>-debug.apk
adb install -r app/build/outputs/apk/debug/xr-camera-*-debug.apk
```

- Gradle runs on JDK 21: `gradle/gradle-daemon-jvm.properties` asks for it, and Gradle finds an installed one itself (whatever `JAVA_HOME` is). `local.properties` (not in git) points at the SDK (`sdk.dir=<path to the Android SDK>`); without it Gradle uses `ANDROID_HOME`.
- **Build number:** the commit count of HEAD (so a full clone, not a shallow one), or `-PbuildNumber=<n>`; it is also the `versionCode`. Settings shows it at the bottom with the version and the commit (`+` when built with uncommitted changes), and the APK is named after it.
- Toolchain: AGP 9.5.1 (its built-in Kotlin, pinned to 2.3.21), Gradle 9.9.0, compileSdk/targetSdk 37, **minSdk 31** (Android 12).
- The only library is Java-WebSocket 1.6.0 (MIT). OkHttp only does clients, so it cannot be the server here.
- **Signing:** debug and release builds are both signed with `app/debug.keystore`, which is in git (passwords `android`), so every machine and CI sign alike and a newer APK installs over an older one. The key is public on purpose: the app is not published to any store. An APK signed with another key (an older build made with `~/.android/debug.keystore`) has to be uninstalled once first.

## CI and releases

`.github/workflows/build.yml` (GitHub Actions) runs `./gradlew assembleRelease testDebugUnitTest` on every push and pull request, with the full history so the build number is right. The release APK is kept as the run's artifact (*xr-camera-release*) for 30 days.

To publish a version, set `appVersion` in `app/build.gradle.kts`, commit, and push a tag:

```bash
git tag v0.1.0
git push origin v0.1.0
```

The tag's run then makes a GitHub Release with the APK (`xr-camera-<version>-<build>-release.apk`, and the same file as `xr-camera-release.apk`) and marks it **Latest**.

Why a release: Actions artifacts always expire, after at most 90 days on a public repository (400 on a private one; the `retention-days` setting or the repository's Actions settings choose less), and they cannot be pinned or marked latest. Release files are kept until the release is deleted. *Latest* is a mark on one release: the workflow sets it (`gh release create --latest`), or on GitHub open the release, *Edit*, tick *Set as the latest release*. `https://github.com/<owner>/<repo>/releases/latest` and `https://github.com/<owner>/<repo>/releases/latest/download/xr-camera-release.apk` always point at it.

To put the repository on GitHub: create an empty repository there, then `git remote add origin git@github.com:<owner>/<repo>.git` and push the branch (and make it the default). The workflow runs on the first push; the release job needs nothing else (it uses the run's own token).

## Use

1. **Settings:** set the name (sent to the OpenXR app in the capabilities, to tell phones apart; empty means the phone's device name), the shared key (**Generate** makes 32 random characters, **Copy** puts it on the clipboard), the port (8787), the host to listen on (**All interfaces**, or one interface's IPv4 or IPv6 address: Wi-Fi, mobile data, VPN, loopback for `adb forward`; the interface is kept, so a new DHCP address on it still works), the camera, **Video (camera)** (on by default) and **Audio (microphone)** (off by default); turning either on asks for its permission. Both may be off: the server still runs, and its capabilities tell the client what is off (audio only, for speech to text, needs no camera). Save (a running server restarts). **Show capabilities** shows what the OpenXR app can choose from, exactly as it is sent to it.
2. **Start server.** Below the status the main screen lists the selected camera and its native modes, grouped by aspect ratio (widest first), each with its capture rates. The screen shows the address to give the OpenXR app (`ws://<ip>:8787/xrcam`), the connected client, the stream it asked for, the frames and Mbps sent, the frames dropped, the client's own stats, and the audio (off in Settings, ready, or what runs: format, gate, sending or waiting for voice).
3. On the Linux machine: `scripts/run.sh --camera-host <ip> --camera-key-file <file with the key> [--camera-size 960x540 --camera-fps 15 --camera-bitrate 1.5]` (see the demo's README).

**The client chooses the stream** (protocol v2, `PROTOCOL.md` section 6). After the handshake the phone sends its capabilities for the chosen camera, and streams nothing until the client's START:

- **Modes:** every size the camera itself delivers to the encoder (*native*: its image processor scales the whole field of view, at no cost) and smaller sizes of the same aspect that only the encoder accepts (*non-native*: the camera captures the `source` mode and the GPU scales it down, `GlScaler.kt`; only in 16:9, 16:10, 4:3, 3:2 and 1:1, and none within 8 px of another mode). The OPPO offers 60: 34 native, 26 scaled. Each lists the rates the camera captures at (`captureFps`) and the range of whole rates that can be sent (`fps`, 1 up to the highest).
- **Lower rates:** below the camera's rate frames are dropped before encoding: by the encoder's input surface (`KEY_MAX_FPS_TO_ENCODER`) for a native mode, by the GPU scaler otherwise. The camera keeps its own rate, so exposure and motion do not change.
- **Bitrate:** 0.5 Mbps up to the encoder's limit (at most 50 Mbps), CBR where the encoder takes it. The bitrate is what sets the bandwidth.
- **Profile:** High or Baseline. **Rotation:** `auto` (the phone measures how it is held, as before) or a fixed 0/90/180/270 the client turns the pictures by; the pictures are always encoded as the sensor gives them.
- A START that does not fit is refused with a reason the client shows; STOP stops the camera and encoder, the connection stays.
- **Video off** in Settings: the capabilities say `"video": {"enabled": false, "reason": "off in settings"}` (or `"no camera permission"`), every START is refused, and the camera is never opened; the modes are still listed. Likewise audio off still lists its codecs and rates, with `"enabled": false`.

**Audio** (`PROTOCOL.md` section 8), only with Audio on in Settings: the client turns the microphone on with AUDIO_START and off with AUDIO_STOP, independently of the video, and it stops when the client leaves. Meant for speech to text:

- **Formats:** PCM 16-bit mono at 16, 24 or 48 kHz (16 kHz is what Whisper takes; 256 kbps while sending), or Opus at 48 kHz, 6–64 kbps (MediaCodec's encoder; about a tenth of PCM's traffic). Captured with Android's `VOICE_RECOGNITION` source (little processing) or `MIC`.
- **Microphone:** the phone's own, or, with **Audio (Bluetooth/USB microphones)** on in Settings, a connected Bluetooth, USB or wired headset (the capabilities list them, and are sent again when one comes or goes). A Bluetooth headset is recorded as a call: music on it pauses, and the audio is call quality (8 or 16 kHz). If the headset disconnects, the audio stops and the client is told. Turning it on asks for *Nearby devices* (Bluetooth), and the Settings checks list it with an Allow button, plus whether Bluetooth is on: without the permission the headsets still work, but their addresses are anonymised. USB and wired microphones need no permission.
- **Voice gate:** only speech is sent. Each 20 ms frame's RMS level (dBFS) is compared with the client's threshold; the gate opens with the last `prerollMs` (300) before it, and closes once the level has stayed below for `hangoverMs` (600). Each opening is a numbered segment, the unit to hand to a speech model. The client can change the threshold while it runs, ask for the level every 250 ms (to pick a threshold), or send everything (no threshold).
- The service then also has the microphone foreground type; Android shows its microphone indicator while the capture runs (from AUDIO_START to AUDIO_STOP).

The server runs as a foreground service (type connectedDevice, plus camera with Video on and microphone with Audio on, each when permitted) with a notification that has a Stop action, and keeps running with the screen off, the phone locked or another app in front. If another app takes the camera (the system camera, a video call), the stream pauses and resumes by itself once the camera is free again; the client stays connected.

**Running in the background** (bottom of Settings) checks what can still stop or freeze the server and has a button for each: the camera and notification permissions, battery optimization (turn it off: "Let app always run in background"), the "Restricted" battery setting, and pausing the app when unused. The phone maker's own limits (ColorOS auto launch and background activity, MIUI autostart, Samsung sleeping apps) cannot be read by apps; that row opens App info, where they usually are. The main screen says how many of these need fixing. Must be started from the app (Android does not let a camera or microphone service start in the background), so it does not restart by itself if the phone kills it. The camera and encoder only run from a client's START to its STOP (or its leaving, plus 3 s, so a reconnect asking for the same stream is quick). Wi-Fi is held in low-latency mode while the server runs.

## How it works

| File | Does |
|---|---|
| `StreamService.kt` | the foreground service: owns the server, sends the capabilities, checks a client's START against them and starts and stops the camera, scaler and encoder |
| `XrCamServer.kt` | the WebSocket server: HMAC challenge-response with the shared key, then AES-GCM records; one client at a time (a new one replaces the old one), sent frames only between its START's CONFIG and a not-streaming STATE; drops frames up to the next keyframe when the socket backs up |
| `Capabilities.kt` | the CAPABILITIES document (native and GPU-scaled modes, their frame rates, bitrate range, profiles) and the check of a START against it |
| `GlScaler.kt` | camera → SurfaceTexture → OpenGL ES → encoder surface: scales to non-native sizes (four-tap downscale) and drops frames to the rate asked for |
| `H264Encoder.kt` | MediaCodec `video/avc` from an input surface: `KEY_FRAME_RATE` = the rate sent, `KEY_MAX_FPS_TO_ENCODER` when the camera feeds it faster, CBR (asked for even when the encoder does not list it; VBR only if it refuses), `KEY_I_FRAME_INTERVAL` 2 s, `KEY_LOW_LATENCY` 1, `KEY_PRIORITY` 0, `KEY_MAX_B_FRAMES` 0, on-demand IDR through `PARAMETER_KEY_REQUEST_SYNC_FRAME`; SPS/PPS put in front of every keyframe |
| `AudioCapture.kt`, `VoiceGate.kt`, `AudioCaps.kt`, `AudioInputs.kt` | the microphone from AUDIO_START to AUDIO_STOP: AudioRecord in 20 ms frames, the voice gate (pre-roll, hangover, segments; `VoiceGateTest.kt`), PCM or MediaCodec Opus in ~100 ms records, levels; the capabilities' `audio` and the check of an AUDIO_START (`AudioCapsTest.kt`); the microphones offered (`audio.inputs`) and the Bluetooth call link |
| `CameraSource.kt` | Camera2 into the encoder's surface (or the scaler's), with the AE frame rate pinned to [fps, fps] |
| `PictureRotation.kt` | how far the client must turn the pictures to show them upright (sensor mounting + how the phone is held, from the accelerometer); sent in CONFIG, again when the phone turns |
| `Insets.kt` | keeps the screens clear of the system bars (apps targeting SDK 35+ are always drawn edge to edge) |
| `CameraCaps.kt` | which cameras can stream, and the AVC encoder used |
| `Crypto.kt`, `Protocol.kt` | the protocol's crypto, message types and payloads; `CryptoTest.kt` checks them against the test vectors shared with the Node client |
| `MainActivity.kt`, `SettingsActivity.kt`, `Settings.kt` | the UI (status and Start/Stop server; name, key, port, host, camera, audio, Show capabilities, background checks) and the stored settings |

## Tested on a phone

OPPO CPH2719 (Android 16, Dimensity 8300) over Wi-Fi: `c2.mtk.avc.encoder`, 1920x1080@30 High at 10 Mbps CBR, 30 fps sent and decoded with no drops, to the OpenXR app on WebGL2 and WebGPU. Notes from it:

- **60 fps:** only frame rates the camera lists for ordinary sessions are offered; this phone keeps 60 fps for high-speed sessions, so it offers 30 only. Sizes up to 2648x1200 and 2560x1920 are offered.
- **CBR:** the MediaTek encoder declares no bitrate modes (Android then reports VBR only) but takes CBR: the output format says `bitrate-mode=2`, and a still scene still sends 10 Mbps.
- **Rotation:** the back sensor is mounted at 90°, so held upright the phone sends the pictures sideways; CONFIG's `rotation` tells the OpenXR app to turn them. Turning the phone updates it without a keyframe.
- **Permissions:** ColorOS refuses `adb shell pm grant`; grant camera and notifications in the app's own dialogs (Start server asks).
- **Background:** with the app in the background, the screen off and the phone locked it streams 30 fps with no drops, also in forced deep Doze (`adb shell dumpsys deviceidle force-idle`) without the battery exemption: a foreground service keeps its network. The system camera opened over the lock screen takes the camera; the stream resumes when it closes.

## Testing with the emulator

The emulator works as a phone (its camera gives 1920x1080@30 on the front camera). The OpenXR app reaches it through adb:

```bash
adb forward tcp:8787 tcp:8787
# then, in the demo: --camera-host 127.0.0.1
```

The emulator's software encoder offers only Baseline (the app falls back to it, and the status line shows the profile in use). It also rejects `KEY_PREPEND_HEADER_TO_SYNC_FRAMES`, which is why the app adds SPS/PPS to keyframes itself.
