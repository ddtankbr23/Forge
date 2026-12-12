# LumpForge audio add-ons

## Distribution and selection

Audio add-ons are not downloaded or installed by LumpForge. Users obtain an add-on separately (for example, from the repository's GitHub Releases page) and select the downloaded package through **Settings > Audio**.

SoundFont 2 banks (.sf2) are selected separately through the same settings page. A SoundFont is only required by engines that support or require it.

## Package format

The planned external engine package extension is `.lfplugin`. It is a ZIP archive containing:

- `manifest.json` with the add-on identifier, display name, version, engine type, minimum Android API, supported ABIs, entry library and whether an SF2 bank is required.
- Native engine libraries under `lib/arm64-v8a/`.
- Any required license and third-party notice files.

The first supported ABI is `arm64-v8a`. Package validation, private-storage import, signature/hash verification and the runtime adapter/loader are implemented as a separate stage; selecting a package in Settings only remembers the user-selected document URI until that loader is available.

## Security

LumpForge must not load arbitrary shared libraries from public/shared storage. A future loader must validate the package manifest and expected ABI, verify a trusted SHA-256 digest or signed release metadata, copy the package into app-private storage, and load only a library that implements the documented LumpForge audio-engine interface.

## GitHub Releases

GitHub Releases may host versioned `.lfplugin` assets for manual download. LumpForge itself does not fetch those assets automatically.
