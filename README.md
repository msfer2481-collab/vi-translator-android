<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="VI Translator logo" width="160" />
</p>

<h1 align="center">VI Translator - Android</h1>

<p align="center">Live translations of your console game on your TV, with only a phone: no PC.</p>

---

## What it does

The phone reads the game from your console over the home network, and translates its subtitles and
objectives. Only the translated text goes to the TV, where a VI Translator TV app
([Android TV](https://github.com/vi-translator/vi-translator-android-tv), LG webOS, Samsung Tizen)
draws it over the game. The TV keeps showing the console's own HDMI picture at full quality.

- **PlayStation 5:** PS Remote Play, through [chiaki-ng](https://github.com/streetpea/chiaki-ng).
  The stream is decoded straight into memory, never shown, with no sound; about 4 frames a second
  are read.
- **Xbox:** Xbox Remote Play over WebRTC ([Google's libwebrtc](https://github.com/GetStream/webrtc-android)),
  the way xbox.com's player talks to the console (as the open-source XStreaming and Greenlight do):
  the stream is decoded straight into memory, never shown, with no sound or controller. Signing in is
  a code typed at microsoft.com/link. Microsoft's own web player inside the app stays as a choice.
- **USB capture card:** the console's HDMI into the card, the card's USB into the phone. Read as an
  external camera when Android offers it as one (Camera2), else with the app's own USB video driver
  ([libuvc](https://github.com/libuvc/libuvc) over [libusb](https://github.com/libusb/libusb), on the
  file descriptor Android's USB host API gives once the user allows it): MJPEG (decoded by Android),
  YUY2 or NV12, 1080p (or 4K) up to 60 fps, as the card offers. No sound.
- **Reading:** Google ML Kit text recognition, on the phone (Latin script).
- **Translating and the TVs:** VI Translator's shared core (the `vi-translator-core` Rust crate),
  which also serves the TV page on the home network, so the TV apps connect to the phone just as
  they do to the PC app.

## Setup

1. **Console.**
   - *PS5:* turn on Remote Play on the PS5 (Settings › System › Remote Play). In the app, find the
     PS5, sign in to PSN **with a second account, not the one you play with** (Remote Play signs it
     in on the PS5; the app keeps only its account ID), and type the 8-digit PIN the PS5 shows under
     *Link Device*.
   - *Xbox:* turn on remote features on the Xbox. In the app, get a sign-in code, enter it at
     microsoft.com/link with the Xbox's Microsoft account, and choose the console (once).
2. **TV:** open VI Translator on the TV: it shows a 6-digit code. In the app, *Find TVs*, pick it,
   type the code, *Connect*.
3. **Game and language**, then **Start translating**. Keep the app open while playing (the phone's
   screen can be off; Microsoft's web player, if chosen instead, needs it on).

## Phone Screen

Choose **Source → Phone Screen** and allow VI Translator to display over other apps.
Pick the game in Android's screen-sharing dialog when single-app sharing is available.
Older Android versions offer full-screen sharing. You can start another session from Play.

Phone Screen feeds the shared translation reader and requires a build with the native
core. Set the game profile, read areas, language and translation service the same way
you do for the console sources. The overlay uses the core's original viewer and
passes touches through. It is fitted to the captured aspect ratio on the display.
Android supplies the selected app's capture size and visibility on supported versions
but does not expose the app's display position to MediaProjection. For correct overlay
placement, use a full-screen game rather than split-screen or a floating window.

**Automatic** follows the captured content. **Portrait** and **Landscape** pause
capture in the other orientation. Stop from **Play**, the translation notification,
or Android's screen-sharing controls. Android may hide overlays over sensitive apps
and returns blank content for protected windows.

The **Build** workflow publishes a signed debug APK as the
`vi-translator-android-debug` artifact. Download and extract it from the workflow run
on GitHub, then open `app-github-debug.apk` on the phone. Android requires the same
signing key to install it as an update over an existing copy.

## Build

The PS Remote Play library (chiaki-ng, in `third-party/chiaki-ng`, a submodule pinned to a release)
is built on Linux only: it needs `protoc` and builds OpenSSL from source. Its Android JNI layer is in
`native/jni` (from chiaki-ng's Android app, with this app's package and no audio). The USB video
driver (`libvit-uvc.so`: libusb and libuvc, submodules in `third-party/` pinned to releases, and
`native/uvc`) is built with it.

```sh
git submodule update --init         # chiaki-ng, libusb, libuvc (native/build.sh fetches chiaki-ng's own)
docker/build.sh                     # in Docker: the native libraries, then the debug APK
docker/build.sh native              # the native libraries only, into native/out/jniLibs
./gradlew assembleDebug             # (any OS) the app, with native/out/jniLibs if it is there
```

Without `native/out/jniLibs`, the app still builds and runs: PS Remote Play then says it isn't in
this build. `-PrequireNative` makes Gradle refuse to build without it (CI and releases).

On Linux with the NDK, `native/build.sh` runs without Docker (`ANDROID_NDK_HOME`, plus `ninja`,
`protoc` and Python's `protobuf`). `ABIS="arm64-v8a"` builds one ABI (default: `arm64-v8a x86_64`).

### The core

Reading and translating are VI Translator's shared core, the same code as the desktop app:
`vi-translator-ffi` in [vi-translator-client-core](https://github.com/vi-translator/vi-translator-client-core),
the core shared by the desktop, Android and iOS apps, at the commit named in `native/core.ref`. The app gives it whole frames
(`processFrame`); the core crops its areas, has ML Kit read them (`read/MlKitRecognizer.kt`, called
synchronously), translates, and serves the TV page. Its Kotlin bindings are in
`app/src/main/kotlin/app/vitranslator/core/` (generated by UniFFI; calls go through JNA).

```sh
VIT_CORE_DIR=../path/to/vi-translator-client-core docker/build.sh   # also builds libvi_translator_ffi.so
```

`native/build.sh` builds it with `cargo ndk` and copies its bindings into the app, so they always
match the library (CI checks the committed copy is the same). Without the core's library the app
uses a stand-in (`core/StubCore.kt`): the real TV connection and TV page, but no translation (lines
are marked with the language).

Lines the translation memory knows (reviewed translations, downloaded from vitranslator.app) are
translated first, for free. For the others, the default service is the free local translator
("Local (offline)"): the core has no offline model in the phone build, so it calls the app's
`DeviceTranslator`, Google's on-device translation (ML Kit, `run/MlTranslate.kt`). Each language's
model (about 30 MB) downloads on first use or from Translator › Service, then it works offline.
"Translation memory only" asks nobody; DeepL, Azure, Google, LibreTranslate, Claude and OpenAI
take the user's own key.

Debug builds, on an emulator: `--es demo_text "…"` feeds the core a drawn subtitle (read with ML Kit,
translated with the service chosen); `--es bench_translate ar` times ML Kit on `files/bench.json`.

### Testing on emulators

Two emulators can't see each other (each is behind its own NAT): go through the PC with adb.

```sh
adb -s <tv> forward tcp:18792 tcp:8792      # the phone reaches the TV app at 10.0.2.2:18792
adb -s <phone> forward tcp:8791 tcp:8791    # the TV reaches the phone's page at 10.0.2.2:8791
adb -s <phone> shell am start -n app.vitranslator.phone/.ui.MainActivity --es advertise 10.0.2.2:8791
```

(`advertise`, debug builds only, with the stand-in core: the address the phone gives the TV for its
page. The real core gives the phone's own address, which an emulated TV can't reach; and it pairs
on the TV app's own port only: forward host port 8792 itself, `adb -s <tv> forward tcp:8792 tcp:8792`.)

## Releases

Pushing a tag like `v1.2.3` builds the signed APK and attaches it to a GitHub Release
(`.github/workflows/release.yml`); the app offers each newer release and hands it to Android's
installer, which only installs it over the app when it is signed with the same key. The key is in
the repository's secrets: `ANDROID_KEYSTORE_B64` (the keystore, base64), `ANDROID_KEYSTORE_PASSWORD`,
`ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`. Keep a backup of the keystore.

## License

[GNU AGPL v3](LICENSE), as it includes chiaki-ng (AGPL-3.0, with an OpenSSL exception); chiaki-ng's
own files keep their license notices, as do libusb's (LGPL-2.1) and libuvc's (BSD). PlayStation, PS5 and PS Remote Play are trademarks of Sony
Interactive Entertainment; Xbox is a trademark of Microsoft. This app isn't made or endorsed by
either.
