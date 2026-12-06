# Jitsi TV HD (Native UVC Client for Android TV)

> [!NOTE]
> **Development Note:** This is a personal hobby project built with AI-assisted coding and debugging to solve a specific Sony BRAVIA Android TV USB webcam issue at home.

An unofficial, native Android TV Jitsi Meet client built to deliver **720p @ 30fps** hardware-encoded WebRTC video from a USB UVC webcam on Android TV devices (tested on **Sony BRAVIA 4K VH2**, Android 12 / API 31, `armeabi-v7a`, with a **Logitech MX Brio**).

## Why this architecture?
* On Sony BRAVIA (MediaTek `MtkCamera3`) TVs, Android's built-in V4L2/MJPEG camera HAL times out (`v4l2CameraInit: iResult -8` / `VIDIOC_DQBUF EAGAIN`) at 720p/1080p with many USB webcams — leaving only 480p YUV reliable through standard Camera2.
* Browser/WebView `getUserMedia` shims cap out around ~8–11 fps at 720p due to WebView IPC overhead.
* **This app** combines the native **Jitsi Meet Android SDK (`11.6.3`)** with a patched `react-native-webrtc` AAR (`CameraCaptureController.class` stripped) and an in-process **libuvc (`com.herohan:UVCAndroid:1.0.13`)** `VideoCapturer` (`UvcVideoCapturer.kt`). It renders **1280×720 @ 30fps** frames directly onto WebRTC's `SurfaceTextureHelper` so GPU `TextureBuffer`s feed straight into WebRTC's hardware **H.264** encoder (`OMX.MTK.VIDEO.ENCODER.AVC`) in `COLOR_FormatSurface` mode — zero CPU YUV conversion and no MediaTek ByteBuffer chroma mismatch.
* The webcam's USB microphone works natively through Android's `AudioManager`.

## Hardware Notes (Sony BRAVIA 4K VH2)
* **USB port:** Plug the USB webcam directly into the **blue USB 3.0 (900mA / HDD REC)** port.
* **ABI support:** Builds for both `armeabi-v7a` (32-bit ARM, e.g., Sony BRAVIA VH2) and `arm64-v8a` (64-bit Android TVs).

## Key Files
* `app/src/main/java/com/bravia/jitsinative/MainActivity.kt` — Android TV Leanback launcher, D-pad form for Server URL / Room / Display Name (saved in `SharedPreferences`), ADB intent launcher, and Jitsi conference options.
* `app/src/main/java/com/bravia/jitsinative/TvJitsiActivity.kt` — `JitsiMeetActivity` subclass with duplicate-join prevention, optional local internal-auth auto-login, an auto-hiding (10s) D-pad bottom control bar (`Mute Mic`, `Camera Off`, `Hide`, `Hang Up`), and automatic hangup + app exit on TV standby (`ACTION_SCREEN_OFF` / `com.sony.dtv.intent.action.SCREEN_OFF`) or Home/input switch.
* `app/src/main/java/com/bravia/jitsinative/UvcVideoCapturer.kt` — Direct `libuvc` 1280×720 @ 30fps `org.webrtc.VideoCapturer` rendering directly onto WebRTC's `SurfaceTextureHelper` (`COLOR_FormatSurface`).
* `app/src/main/java/com/oney/WebRTCModule/CameraCaptureController.java` — Drop-in override returning `UvcVideoCapturer`.
* `app/libs/react-native-webrtc-patched.aar` — `react-native-webrtc:124.0.7-jitsi-21432059` with `CameraCaptureController*.class` removed so the custom controller overrides it cleanly.

## Optional: Local Build Defaults
By default, the app starts with `https://meet.jit.si` and lets you enter and save your server URL, room, and display name using the TV remote.

If you want your local build prefilled with your own private Jitsi server, room, and display name, copy `tv.local.properties.example` to `tv.local.properties` (which is gitignored):

```bash
cp tv.local.properties.example tv.local.properties
```

## Build & Deploy
Requires JDK 17 and Android SDK (API 34).

```bash
./gradlew assembleDebug --no-daemon

# Replace <TV_IP> with your Android TV's LAN IP (USB debugging enabled in Developer options)
adb connect <TV_IP>:5555
adb -s <TV_IP>:5555 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <TV_IP>:5555 shell pm grant com.bravia.jitsinative android.permission.CAMERA
adb -s <TV_IP>:5555 shell pm grant com.bravia.jitsinative android.permission.RECORD_AUDIO
```

## Quick-Launch a Room via ADB
```bash
adb -s <TV_IP>:5555 shell am start -n com.bravia.jitsinative/.MainActivity \
  --es server "https://meet.jit.si" \
  --es room "your-room-name" \
  --es name "Living Room TV"
```

## Regenerating `react-native-webrtc-patched.aar`
If you want to rebuild the patched AAR yourself from Jitsi's Maven repository:

```bash
mkdir -p /tmp/webrtc-patch && cd /tmp/webrtc-patch
curl -LO https://github.com/jitsi/jitsi-maven-repository/raw/master/releases/com/facebook/react/react-native-webrtc/124.0.7-jitsi-21432059/react-native-webrtc-124.0.7-jitsi-21432059.aar
unzip react-native-webrtc-124.0.7-jitsi-21432059.aar -d aar_unpacked
zip -d aar_unpacked/classes.jar 'com/oney/WebRTCModule/CameraCaptureController*.class'
(cd aar_unpacked && zip -r ../react-native-webrtc-patched.aar .)
```

## Disclaimer
This is an unofficial open-source project and is not affiliated with or endorsed by Jitsi or 8x8, Inc.

## License
Apache License 2.0 — see [LICENSE](LICENSE).
