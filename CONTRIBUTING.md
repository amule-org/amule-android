# Working on the Android app

`main` builds the native Android interface, which is the only interface. The earlier WebView interface was a proof that the aMule core runs on Android and has been stripped from the app; its last state survives only in the `v0.1.3-webview-preview`, `v0.1.6`, `v0.1.7` and `v0.1.9-native-preview` tags.

Both interfaces used the same application ID, Android service, completed-download exporter, native aMule binaries and core patch, so their APKs replaced one another on the same device. That still holds for anyone comparing against an older WebView build.

## Keep the shared code together

All shared service, exporter, native-core, build and CI changes go on `main`. To compare against the last WebView state, diff it from the `v0.1.9-native-preview` tag.

The `webui-archive` branch predates the native UI and adds nothing that `main` lacks. Its tip is an ancestor of `main` and the four WebView preview tags point at or just below it, so deleting the branch loses no history and only needs a tag diff to recover. Then continue with the build and check section below.

## Build and check

Build with `./gradlew assembleDebug`. CI builds the packaged APK, runs exporter instrumentation tests on an Android 16/API 36 emulator, and then installs the packaged APK to check its daemon, local API and foreground service. A passing run retains the tested APK and its SHA-256 checksum as a downloadable Actions artifact for 30 days. See [TESTING.md](TESTING.md) for the physical-device review record and remaining coverage.

The ARM64 native executables are checked in. To rebuild them from the pinned aMule source and Android patch, follow [native-core/README.md](native-core/README.md); an APK build alone does not rebuild them.
