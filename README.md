# LumpForge

Android file explorer and game-resource editor, focused initially on Doom WAD and PK3 archives.

## Product scope
The interface takes inspiration from advanced file managers, but it is not intended to reproduce every feature or menu from MixSilver. Only features relevant to exploring, inspecting, organizing, and editing game-resource files will be included. Unrelated general-purpose actions (for example, email sharing, encryption/decryption, and similar utilities) are out of scope unless explicitly requested later.

## Platform
- Minimum Android version: 11 (API 30)
- Supported native architecture: arm64-v8a
- Language: Kotlin
- UI: Jetpack Compose
- Build: Gradle / Android Gradle Plugin

## Distribution and project scope
- Personal, non-commercial project.
- Optional audio engines will be separate APKs installed manually; they are not bundled in LumpForge.
- The FluidSynth companion requires a user-selected SoundFont 2 (.sf2) file.
- Not intended for publication on Google Play; APKs are built for direct/manual installation.

## Audio playback
- Android's built-in MIDI player remains the default.
- Optional FluidSynth audio engine is supplied as a separately signed companion APK.
- TinySoundFont remains planned as a separate optional engine.

## Current prototype
- Select a folder through Android's Storage Access Framework.
- Browse folders and list their files.
- Show basic file type and size information.
- Select a file to inspect its basic details.

Folder access is limited to the location explicitly selected by the user. WAD/PK3 archive inspection, multi-selection, tabs, preview panes, and editing tools will be added in later iterations.

## Build
GitHub Actions builds **Debug APKs only** on pushes to `main` and on manual workflow dispatch. Release APKs are not built by the workflow for now.

Each workflow run publishes a `LumpForge-debug-<commit>` artifact containing:
- The main LumpForge Debug APK.
- The optional FluidSynth add-on Debug APK.

Download both APKs from the workflow run's **Artifacts** section. No release-signing secrets are needed for Debug builds.
