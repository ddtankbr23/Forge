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

The companion has no launcher activity or app-drawer icon. On a user-initiated MIDI Play action, LumpForge explicitly starts it with `startService()`, binds with `BIND_AUTO_CREATE`, and clears the started state after `onServiceConnected`. The live binding then owns the service lifetime; no activation screen or foreground notification is required.

## Playback lifecycle
The Messenger handler snapshots the command code, reply messenger, and both `ParcelFileDescriptor` objects before returning. Android recycles incoming `Message` instances after handler dispatch; background coroutines must never retain or inspect the original `Message`. Pause, resume, stop, and play commands use the captured values.


The FluidSynth companion is a bound-only Android service. It is created automatically when LumpForge binds with `BIND_AUTO_CREATE` and Android destroys it after the last client unbinds. It does not show a foreground-service notification. This ties playback to LumpForge's service connection: closing LumpForge releases the binding and the companion's `onDestroy` stops and closes the native player. The trade-off is reduced process priority and less reliable playback while LumpForge is in the background under memory pressure. LumpForge keeps its service binding across `onServiceDisconnected`; Android can reconnect the same binding after recreating the service.

## IPC protocol
The add-on exports `com.lumpforge.audioengine.BIND` and uses Android Messenger IPC. Commands: PLAY (1), PAUSE (2), RESUME (3), STOP (4). Service events: STARTED (101), PAUSED (102), STOPPED (103), COMPLETED (104), ERROR (199), and PROGRESS (106). LumpForge also reports a local RECONNECTING (105) state while Android restores a disconnected service binding. PROGRESS is emitted after command receipt, file copy, native initialization, and play request.

MIDI and SoundFont data are passed with read-only ParcelFileDescriptors. The add-on copies them into its own private cache; no executable library is loaded from shared storage.

## Trust and permission
LumpForge checks the add-on signing-certificate digest during discovery. The companion service also compares the calling UID's signing certificate with its own before accepting Messenger commands. Both APKs must therefore be signed with the same Release key.

## Licensing
The Kotlin wrapper is Apache-2.0. FluidSynth is LGPL-2.1. FluidSynth remains dynamically linked in the companion; preserve the applicable license and third-party notices when redistributing the add-on.
