# aMule for Android — version 0.1.11

## What the app is

aMule for Android is a native Android interface for using aMule. It can run aMule on the phone for a standalone setup, or control an aMule core running on another computer. Both modes use the same native app and screens.

## Local mode

Local mode is the default when the app starts. The Android foreground service runs the bundled aMule daemon and its API service on the phone. The app talks to that API through the phone's loopback address. Downloads, incomplete files and aMule configuration belong to the phone. The service keeps aMule running while the app is in the background and can recover a failed local process.

This mode is intended for people who want to install aMule on an Android device without first setting up another computer or server.

## Remote mode

People who already run aMule elsewhere can choose **Connect to remote host** from the app's navigation menu. They enter the remote host, EC port and password, then test the connection. The saved password is masked in the field; holding **Show** reveals it temporarily.

In remote mode, the app starts its local `amuleapi` service as a bridge, but does not start the phone's aMule daemon. That API service listens only on `127.0.0.1` and connects to the selected aMule core using aMule's encrypted EC remote-control protocol. The app does not expose its local HTTP API to the network.

The native screens then read from and send commands to the selected remote core. Downloads started in remote mode run on that remote host and continue there if the user switches back to local mode. The app returns to local mode on a fresh launch; remote connection details are retained so the user can reconnect from the menu.

Encrypted EC protects the remote-control connection, but does not create a network route to the host. The app requires encrypted EC and does not fall back to cleartext, so the remote machine must run aMule 3.1.0 or newer (the release that introduced encrypted EC) with EC enabled, the correct password, and its configured address and port reachable from the phone.

## What changed for this release

- The app now supports both local and remote-core use through one native interface.
- Local mode is the first-run and fresh-launch experience; remote mode is an explicit option.
- Users can switch between local and remote operation from the navigation menu.
- Remote connection failures provide a timeout and actionable host, port and password guidance.
- The remote password field loads the saved credential in masked form and offers press-and-hold reveal.
- The app includes native screens for networks, search, downloads, shared files, clients, messages, statistics, preferences and About.
- The launcher name is simply **aMule**.

## What was removed

The embedded Web UI and its WebView activity have been removed from the Android app. The Web UI was useful during the early work to check that the aMule core could run on Android. The native interface has since become the Android user interface for both local operation and remote control, so maintaining two separate interfaces would duplicate screens, testing and upkeep.

The removal is limited to the Android WebView interface. It does not remove aMule's core, the local API service, or the ability to connect to a remote core.

## Core version

This release bundles aMule 3.2.0 plus the Android core patch, replacing the development commit `f1d4b19` used by 0.1.10. The pinned tag and commit are in [`native-core/core-pin.txt`](native-core/core-pin.txt).

## Requirements and feedback

The APK supports ARM64 devices running Android 13 or newer. Remote mode requires a reachable aMule 3.1.0 or newer core with EC enabled and the correct EC credentials.

Please report bugs or request features through the [GitHub issue tracker](https://github.com/amule-org/amule-android/issues). Include the app version, Android version, device model and steps to reproduce. Do not post passwords or private connection details.
