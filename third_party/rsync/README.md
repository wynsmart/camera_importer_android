# Bundled rsync (arm64-v8a)

The Android app ships an rsync executable for `arm64-v8a`, packaged as
`app/src/main/jniLibs/arm64-v8a/librsync.so` so Android extracts it into the
app's native library directory.

- Upstream build source: <https://github.com/ribbons/android-rsync>
- Release: `v3.5.2` (arm64 binary)
- Upstream rsync version: `3.5.2-g41bbd895` (protocol 33)
- Binary SHA256: `3025fcc55cfdcc0deed0e1b32baf74cdf776f9848282f4998a45e3e23bd80750`
- License: GNU GPL v3 (see `LICENSE` in this directory)

The binary is a standalone, dynamically-linked Android executable. The Android
build uses `useLegacyPackaging = true` so the executable is extracted and can be
run from `ApplicationInfo.nativeLibraryDir`.

Build/verification notes:

- `scripts/build-release.sh` checks the SHA256 above before packaging.
- The Android client invokes rsync without a shell, with a sanitized environment.
- Rsync daemon passwords are stored in the app's private settings and copied to
  a `0600` file under `files/secrets/rsync.pass` at transfer time.
