# CloudVM Runner

CloudVM Runner is an Android control panel for launching and monitoring temporary cloud development environments through GitHub Actions.

## Supported environments

- **Linux** — Ubuntu hosted runners with an XFCE desktop over noVNC, or terminal access through tmate.
- **Windows** — Windows hosted runners with terminal access.
- **macOS** — macOS hosted runners with a remote desktop over noVNC, or terminal access through tmate.
- **AOSP** — Android Emulator system images displayed through noVNC.

The Android app connects to GitHub using a Personal Access Token, dispatches the selected workflow, lists recent workflow runs, opens available connection links, and can request cancellation.

## Android app

The interface is built with Kotlin and Jetpack Compose. The current dashboard redesign uses a Samsung One UI-inspired layout: large rounded surfaces, generous spacing, a bottom navigation bar, system selection cards, session controls, and a dedicated sessions screen.

## Build

The repository includes GitHub Actions workflows:

- `.github/workflows/build-apk.yml` builds a debug APK.
- `.github/workflows/Buildsignedapk.yml` is intended for release signing.
- `.github/workflows/vm-linux.yml`, `vm-windows.yml`, `vm-macos.yml`, and `vm-aosp.yml` launch the corresponding environments.

To build locally with Android SDK and JDK 17 installed:

```bash
gradle assembleDebug --no-daemon
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## GitHub token permissions

Use a fine-grained token restricted to the target repository. The app needs permission to read repository metadata and Actions workflow runs/jobs/logs, dispatch workflows, and cancel workflow runs. Avoid granting organization-wide or unrelated repository access.

## Security warning

Cloud desktop and terminal access are powerful. The current VM workflows use temporary public tunnel URLs and the existing VNC/tmate configuration must be hardened before using this project with sensitive data or in a public production deployment. In particular, do not treat an unlisted tunnel URL as authentication, do not reuse static VNC passwords, and restrict SSH/tmate sessions to the workflow actor. Store signing credentials only in GitHub Actions secrets; never commit keystores or passwords.

CloudVM sessions are temporary hosted runners, not persistent virtual machines. Session availability and maximum runtime depend on GitHub Actions runner limits and account policy.
