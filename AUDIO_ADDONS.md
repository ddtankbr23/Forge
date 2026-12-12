# LumpForge optional audio engines

## Default playback

The main LumpForge APK uses Android's built-in MIDI media support by default. It does not bundle FluidSynth, TinySoundFont, or SoundFont banks.

## Optional engines are separate Android applications

FluidSynth and TinySoundFont will be distributed as separate, optional Android APKs. They are not downloaded by LumpForge and are not bundled in the main application.

The user downloads an add-on APK manually (for example, from this repository's GitHub Releases) and selects it from **Settings > Audio**. LumpForge opens the standard Android package installer; Android asks the user to approve installation. The add-on runs as a separate application in its own Android sandbox. LumpForge does not extract or dynamically load executable libraries from shared storage.

## Engine discovery contract

An add-on APK must:

- Use the first supported ABI, `arm64-v8a`.
- Be signed with the same release signing certificate as LumpForge.
- Export a service with action `com.lumpforge.audioengine.BIND`.
- Declare these service metadata entries:
  - `com.lumpforge.audioengine.API_VERSION` = integer `1`.
  - `com.lumpforge.audioengine.ENGINE_ID` = stable engine identifier, such as `fluidsynth` or `tinysoundfont`.
  - `com.lumpforge.audioengine.ENGINE_NAME` = display name.
  - `com.lumpforge.audioengine.REQUIRES_SF2` = boolean.
- Provide the documented Binder API. The API will pass MIDI and optional SoundFont files using file descriptors rather than copying large assets into the main application.

LumpForge discovers compatible add-ons through the declared service action and checks that their APK signing certificate matches its own before listing them. Unknown, unsigned, or differently signed services are ignored.

## SoundFonts

SoundFont banks (`.sf2`) are selected separately through **Settings > Audio**. A bank is optional for Android's built-in MIDI player and is only passed to an external engine that declares `REQUIRES_SF2 = true`.

## Installation permission

Selecting an APK invokes Android's user-confirmed package installer. Android may ask the user to enable **Allow app installs** for LumpForge in system settings. No installation occurs silently.

## GitHub Releases

GitHub Releases may host versioned FluidSynth and TinySoundFont companion APKs for manual download. LumpForge does not access GitHub or download executable code itself.
