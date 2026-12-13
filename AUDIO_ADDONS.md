# LumpForge audio engine companion APKs

## FluidSynth companion
- Package: `com.lumpforge.addon.fluidsynth`
- Engine ID: `fluidsynth`
- API version: `1`
- Minimum Android: 11 (API 30)
- ABI: `arm64-v8a`
- Requires a user-selected `.sf2` SoundFont.
- Dependency: `dev.kotlinds:fluidsynth-kmp:1.0.0`.

The companion is a separate Android APK signed with the same Release key as LumpForge. FluidSynth and its native dependencies are not bundled in the main app.

After installing the companion APK, open **LumpForge FluidSynth Engine** once (or use **Activar complemento** in LumpForge → Ajustes de audio), then return to LumpForge and refresh the add-on list. Android can leave a newly installed package in the stopped state until the user opens it.

## Playback lifecycle
The Messenger handler snapshots the command code, reply messenger, and both `ParcelFileDescriptor` objects before returning. Android recycles incoming `Message` instances after handler dispatch; background coroutines must never retain or inspect the original `Message`. Pause, resume, stop, and play commands use the captured values.


The FluidSynth companion is started as an Android `mediaPlayback` foreground service while a track is playing. Android displays an ongoing playback notification so the engine process is less likely to be reclaimed under memory pressure. LumpForge keeps its service binding across `onServiceDisconnected`; Android can reconnect the same binding after recreating the service. Startup and playback acknowledgements have bounded timeouts. Playback's 60-second inactivity timer restarts when the add-on reports a progress stage, and the last reported stage is included in timeout errors.

## IPC protocol
The add-on exports `com.lumpforge.audioengine.BIND` and uses Android Messenger IPC. Commands: PLAY (1), PAUSE (2), RESUME (3), STOP (4). Service events: STARTED (101), PAUSED (102), STOPPED (103), COMPLETED (104), ERROR (199), and PROGRESS (106). LumpForge also reports a local RECONNECTING (105) state while Android restores a disconnected service binding. PROGRESS is emitted after command receipt, file copy, native initialization, and play request.

MIDI and SoundFont data are passed with read-only ParcelFileDescriptors. The add-on copies them into its own private cache; no executable library is loaded from shared storage.

## Trust and permission
LumpForge checks the add-on signing-certificate digest during discovery. The companion service also compares the calling UID's signing certificate with its own before accepting Messenger commands. Both APKs must therefore be signed with the same Release key.

## Licensing
The Kotlin wrapper is Apache-2.0. FluidSynth is LGPL-2.1. FluidSynth remains dynamically linked in the companion; preserve the applicable license and third-party notices when redistributing the add-on.
