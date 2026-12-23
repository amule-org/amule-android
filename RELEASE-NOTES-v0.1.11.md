# aMule for Android 0.1.11

This release moves the bundled core from a development snapshot to the stable aMule 3.2.0 release.

## Highlights

- Bundled `amuled` and `amuleapi` are now built from aMule 3.2.0 plus the Android core patch, instead of development commit `f1d4b19`.
- The move brings in the upstream fixes published between `f1d4b19` and 3.2.0. Those covering code this app runs include:
  - EC session handling: rejecting cleartext packets once a session is sealed (#2158), bounding EC tag nesting depth (#2151), and rejecting malformed tag lengths (#2160).
  - EC file paths: rename traversal, ffprobe and directory confinement (#2150).
  - amuleapi: refusing cookie-authenticated writes from another origin (#2161).
  - Download integrity: not completing a multi-part file before it is verified (#2153), and downloading only over HTTP/HTTPS (#2154).
- The About screen now reports the bundled core version, and the README records it.

## Requirements

- ARM64 Android device running Android 13 or newer.
- Remote mode requires an aMule 3.1.0 or newer core with EC enabled, the correct EC password, and the EC port reachable from the phone. The app requires encrypted EC and will not fall back to cleartext.

## Bundled core

- Bundled aMule core: 3.2.0 (+ Android patch)
- Pinned tag and commit: `native-core/core-pin.txt`

## Report bugs or request features

Use the [GitHub issue tracker](https://github.com/amule-org/amule-android/issues). Include the app version, Android version, device model and steps to reproduce. Do not post passwords or private connection details.
