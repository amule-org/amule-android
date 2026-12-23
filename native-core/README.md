# Native core provenance

The files `app/src/main/jniLibs/arm64-v8a/libamuled.so` and `libamuleapi.so` are Android ARM64 PIE executables (despite the `.so` extension, used so Android packages and extracts them as native libraries). The app launches them as separate processes; it does not load them through JNI.

## Source used

- Upstream: <https://github.com/amule-org/amule>
- Base release: aMule `3.2.0`, commit `0db738ed62ae660de2970db494976ca592bd878b`
- Pin (checked by `build-core.sh`): [`core-pin.txt`](core-pin.txt)
- Local Android/Web UI changes: [`android-core.patch`](android-core.patch)
- aMule source licence: [GPL-2.0-or-later](../LICENSE.md)

Run these commands from the Android project root to reconstruct the modified source tree:

```sh
export AMULE_ANDROID_PROJECT="$PWD"
git clone https://github.com/amule-org/amule.git amule-core
git -C amule-core checkout 3.2.0
git -C amule-core apply "$AMULE_ANDROID_PROJECT/native-core/android-core.patch"
```

The patch is an ordinary `git diff` against that tag's commit. It is not a commit in the upstream aMule repository.

To move to a new aMule release:

1. Check out the new tag and record its peeled commit in [`core-pin.txt`](core-pin.txt).
2. Apply `android-core.patch` to that checkout and resolve any conflicts.
3. Regenerate `android-core.patch` from the resolved tree.

`build-core.sh` refuses a checkout whose commit or tag does not match the pin, and `build-android-deps.sh` calls it, so the same pin governs a full dependency rebuild.

## Build configuration used for the included executables

The binaries were built on Linux x86-64 with Android NDK `28.2.13676358`, Android API 33, ABI `arm64-v8a`, CMake `3.28.3`, and a Release CMake build. The packaged targets are `amuled` and `amuleapi`. UPnP is enabled; IPv6, IP geolocation, uTP, QUIC and native-language catalogs remain disabled. The executables depend dynamically only on Android system libraries (`libc`, `libdl`, `liblog`, `libm`, and `libz`). pupnp/libupnp and IXML are statically linked with the other third-party native dependencies.

The native build used these dependency versions:

| Dependency | Version |
|---|---:|
| wxWidgets | 3.3.3 |
| Boost headers | 1.83.0 |
| Crypto++ | 8.9.0 |
| libcurl | 8.22.0 |
| OpenSSL | 3.5.9 |
| pupnp/libupnp | 22.1.8 |
| zlib | Android NDK 28.2.13676358 system library |

The dependency source archives are not vendored. [`build-android-deps.sh`](build-android-deps.sh) downloads pinned release archives, verifies their SHA-256 digests, builds the Android-target dependencies, then calls [`build-core.sh`](build-core.sh) to build aMule. It builds pupnp with its static client/device libraries, IPv6 and tests disabled, then enables aMule's UPnP support. The aMule CMake patch links pupnp's exported static target, including its IXML and thread dependencies. It is intended for Linux x86-64 with Android NDK `28.2.13676358` and CMake 3.28.3 or newer. It does not install system packages or build the Android wrapper.

Dependencies are built for Android API 29 and the aMule executables for API 33. Boost is headers-only in this build. Source archives, extracted trees, and build products are kept in `native-core/.android-deps/`, which is ignored by Git. Set `ANDROID_DEPS_DIR` to use another work directory or `BUILD_JOBS` to change the default parallelism of two jobs.

After reconstructing the modified aMule source tree above, set the source and NDK paths, then run the complete native build from the Android project root:

```sh
export AMULE_SOURCE_DIR="$HOME/src/amule-android-core"
export ANDROID_NDK_HOME="$HOME/Android/Sdk/ndk/28.2.13676358"
./native-core/build-android-deps.sh
```

The script prints the `amuled` and `amuleapi` output paths. It does not overwrite the binaries packaged in the app. Review the outputs, copy them to `app/src/main/jniLibs/arm64-v8a/libamuled.so` and `libamuleapi.so`, then run `./gradlew assembleDebug`. The default aMule build directory is `$AMULE_SOURCE_DIR/build-android`; set `AMULE_BUILD_DIR` to use another location.

For aMule-only iteration after the dependencies are built, use [`build-core.sh`](build-core.sh) directly and set `AMULE_SOURCE_DIR`, `ANDROID_NDK_HOME`, `PUPNP_ROOT`, `WX_CONFIG`, `BOOST_INCLUDE_DIR`, `CRYPTOPP_INCLUDE_DIR` and `CRYPTOPP_LIBRARY` as shown in that script. The scripts pin source versions and archive digests. Compiler and host differences mean this does not promise bit-for-bit identical executables.

The identifiers below describe the 3.2.0-based executables packaged in `app/src/main/jniLibs/arm64-v8a/`. A new build writes fresh executables to the aMule build directory and does not overwrite the packaged files; compiler and linker versions can therefore produce different identifiers, so replace the table and the packaged files together.

## Packaged binary identifiers

| File | ELF Build ID | SHA-256 |
|---|---|---|
| `libamuled.so` | `9a7e30e75c5dc6fcb18f7c0146038f7dda3cb9b8` | `2aa7db30a484c844a17c0d2fc7bf5e2acb48e259476207525771ea586fd2a9bd` |
| `libamuleapi.so` | `5060c1acdbdb31255a680f01abbc41a00d2aa150` | `027a2504b205151e149a487178b10764cc59a65ccab213f51169aa4791d80d68` |
