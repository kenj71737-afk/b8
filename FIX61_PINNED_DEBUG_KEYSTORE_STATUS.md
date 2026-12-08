# FIX61 — Pinned debug keystore (v1.2.40)

## Problem

Every GitHub Actions build generated a fresh debug keystore on the
runner, so every APK had a different signature. A new build could not
install over the previous one (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`);
on the emulator each upgrade needed the root backup → uninstall →
install → restore dance (FIX52–FIX60), and on the user's phone each
upgrade would mean uninstalling and losing settings + API keys.

## Change

- One fixed debug keystore was created (RSA 2048, standard debug
  alias/password, 36,500-day validity) and committed at the repo root
  as `alad-debug.jks` on the ALAD branch. (An Actions-secret route was
  tried first; the available PAT lacks the `workflow` scope needed to
  change the workflow file, so the keystore is committed instead and
  the workflow is untouched.) A backup copy also lives outside the
  source tree on the maintainer machine.
- `app/build.gradle.kts` points the `debug` signing config at
  `alad-debug.jks` when the file exists (standard debug credentials).
  Without the file, Gradle's default debug signing still applies, so
  plain local builds keep working.
- versionName 1.2.40, versionCode 45. No app logic changed.

Certificate SHA-256 fingerprint of the pinned debug key:

```
F0:9E:70:E8:D3:5E:25:6C:31:30:9B:6B:C5:E2:F2:1B:A3:9D:F2:28:36:83:8E:C1:47:AB:30:A0:AF:D6:A5:57
```

This is a **debug** key for a personally sideloaded app, not a release
signing key. Because it is committed, anyone with read access to the
repo can extract it and sign APKs with the same debug identity — the
same trust level as any shared debug keystore. It must never be used
for a public/release build.

## Upgrade note (important)

The first build with the pinned keystore (FIX61) still cannot install
over FIX60 or earlier, because those were signed with throwaway keys.
One last clean install is required:

- Emulator: root backup → uninstall → install FIX61 → restore
  (settings + keys preserved), as before.
- Phone: uninstall the old build, install FIX61, re-enter the Gemini
  keys once.

From FIX62 onward, every build shares this signature and installs
over the previous one, keeping settings and keys.

## Verification

See the verification section appended after the emulator test
(two CI builds with identical certificate fingerprint, then an
in-place `pm install -r` upgrade without uninstall, keys intact).
