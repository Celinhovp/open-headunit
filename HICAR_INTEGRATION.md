# Huawei HiCar — autonomous receiver stack

The HiCar feature is built on the open-source **HicarScreen** protocol stack
(<https://github.com/tonyshengbo/HicarScreen>, Apache 2.0; embeds lwIP 2.2.1, BSD-style,
license in `app/src/main/assets/lwip-LICENSE.txt`). No Huawei/ZLink vendor SDK, native
`.so` libraries, or compatibility notice is required. Only Huawei HiCar is integrated —
no Apple CarPlay or Android Auto code from ZLink.

## What is included

- `app/src/main/java/com/hicar/explorer/`: Kotlin protocol engine (BLE advertising, HiChain
  authentication over RFCOMM, Wi-Fi P2P / USB NCM networking, RTSP/H.264 video, UIBC touch,
  DMSDP audio, mDNS/DNS-SD responder, USB stream framing), plus `HiCarConnectionService`
  (wireless foreground service) and `UsbConnectionService` (USB NCM foreground service).
- `app/src/main/cpp/hicar_usb/`: lwIP 2.2.1 + Android USB NCM port + `usb_ip_jni.cpp`
  (`Java_com_hicar_explorer_usb_NativeIp_*`), built as `hicar_usb_core` and `hicar_usb_ip`.
  The Java package `com.hicar.explorer` is intentionally kept to preserve the JNI symbols.
- `app/src/main/res/xml/hicar_usb_devices.xml`: USB device filter for Huawei VID `0x12D1`.
- `app/src/main/java/com/andrerinas/openheadunit/hicar/HiCarProjectionActivity.kt` and
  `app/src/main/res/layout/activity_hicar_projection.xml`: OpenHeadUnit-styled receiver UI
  (Material toolbar, standby status card, `SurfaceView` for projected video, UIBC touch,
  media keys, USB toggle, projection settings, debug log).
- `app/src/main/AndroidManifest.xml`: BLE/Wi-Fi/Bluetooth/microphone permissions, `bluetooth_le`
  optional feature, the projection activity, and the two foreground services.
- Strings and preferences in the OpenHeadUnit style: `hiCarEnabled` toggle, `hicar_button`
  Home tile, "Huawei HiCar" settings category.
- `app/src/test/java/com/hicar/explorer/`: 11 JVM unit tests covering the protocol and lwIP
  USB network bridge.

## Build / ABI / Android 15+ notes

- Multi-ABI APK (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`). All `.so` files are linked
  with `-Wl,-z,max-page-size=16384` and aligned to 16 KB pages, so Android 15+ (16 KB page
  size) devices can install and load the native USB/IP library.
- `minSdk = 16` (Github flavor), `targetSdk = 36`; `Charsets.UTF_8` is used instead of
  `StandardCharsets` on the older API level. Foreground service types are requested only
  when the corresponding runtime permissions are granted (Android 14+ safety).
- Permissions requested on first open: location (BLE discovery), Bluetooth
  advertise/connect/scan (Android 12+), nearby Wi-Fi devices and notifications (Android 13+),
  microphone (voice input). Bluetooth discoverability is requested when needed.

## Build and test

```bash
export JAVA_HOME=/home/celinho/.android-env/jdk
export ANDROID_HOME=/home/celinho/.android-env/sdk
export ANDROID_SDK_ROOT=/home/celinho/.android-env/sdk

./gradlew :app:assembleGithubDebug :app:testGithubDebugUnitTest :app:lintGithubDebug -PlintGate
```

Output APK: `app/build/outputs/apk/github/debug/com.andrerinas.headunitrevived_4.2.2_debug.apk`
(also exported automatically to the parent workspace folder).

## Using HiCar

1. Settings → Huawei HiCar → **Enable HiCar** to show the HiCar tile on Home.
2. Tap the **HiCar** tile to open the receiver. Grant the requested permissions.
3. **Wireless:** on the Huawei phone open Control Center → Super Device (or Settings →
   Bluetooth → HiCar) and accept the connection.
4. **USB:** tap **USB connection** in the receiver, connect the phone to the head unit USB
   data port, allow USB access, and accept HiCar on the phone.

Projection settings (resolution, FPS, bitrate, DPI, microphone source) apply on the next
connection. The debug log is available from the standby card.

## Attribution

Ported from HicarScreen by tonyshengbo (Apache License 2.0). lwIP 2.2.1 is included under
its BSD-style license (`app/src/main/assets/lwip-LICENSE.txt`).
