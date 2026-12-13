# DataBackup Zygisk Guard

An optional Zygisk module for DataBackup that temporarily prevents apps from restarting while their data is being backed up or restored.

Without it, Android or background triggers can relaunch an app mid-backup and modify its files. DataBackup still force-stops apps and verifies data consistency on its own, but installing this module makes backups and restores much more reliable.

## Requirements

- Android 7.0 (API 24) or later
- Supported ABIs: `arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`
- Zygisk enabled (on KernelSU or APatch, install a compatible Zygisk module such as Zygisk Next or ReZygisk)

## Install

1. Flash `databackup-zygisk-guard-<version>.zip` in your root manager (Magisk, KernelSU, or APatch).
2. Make sure Zygisk (or a compatible Zygisk module) is enabled.
3. Reboot your device.
4. Open DataBackup after a cold start to check that the module is active.

Disabling or uninstalling the module also takes effect after a reboot.

## How it works

- **Temporary by design:** Launch blocking only stays active during an ongoing backup or restore task. Nothing is written to disk, so any lock is automatically cleared when the task finishes, disconnects, or the device reboots.
- **Root-only control:** Only DataBackup's root service can lock or unlock an app UID (over a root-only abstract socket). App processes can only query whether their own UID is locked.
- **Safe exclusions:** System services, shared-UID apps, persistent packages, and DataBackup itself are never blocked.
- **Graceful fallback:** If the module is unavailable, times out, or disconnects mid-task, apps are allowed to start normally and DataBackup falls back to its built-in data verification checks.

See [zygisk_guard_protocol.h](../native/src/main/jni/nativelib/zygisk_guard_protocol.h) for the wire protocol details.

## Build

Run from `source-next/`:

```sh
./gradlew :app:packageZygiskGuard
```

(You can also run `./zygisk-guard/build.sh`, which wraps the same Gradle task.)

- **Output:** `zygisk-guard/build/databackup-zygisk-guard-<version>.zip` (version comes from `module/module.prop`)
- **Build setup:** Configured by [zygisk-guard.gradle.kts](../buildSrc/src/main/kotlin/zygisk-guard.gradle.kts). Uses the Android SDK (`ANDROID_HOME`, `ANDROID_SDK_ROOT`, or `local.properties`) along with the NDK and CMake versions defined in `gradle/libs.versions.toml`.
- **On-demand only:** The module is not bundled into the app APK by default.

## Translations

- Module text is stored in `app/src/main/res/values*/strings.xml` under `zygisk_guard_module_*` and managed through Weblate.
- Keep `%1$s` in `zygisk_guard_module_name` — it is replaced with the localized `app_name` at build time.
- Run `./gradlew :app:generateZygiskGuardLocales` (or rebuild the ZIP) to regenerate the locale files under `zygisk-guard/build/generated/locales/`.
- The module follows the **Android system language** (applied during installation and checked on each boot). Changing the language inside DataBackup alone does not change the module's language.

## Testing

Use a **disposable rooted emulator** for all tests below.

### 1. Companion protocol test

Build the test binary for your emulator's ABI (e.g. `arm64-v8a`) after building the ZIP, then run it as both `shell` (verifies access is denied) and `root` (verifies locks, renewal, and cleanup):

```sh
cmake --build zygisk-guard/build/arm64-v8a --target companion_test
adb -s "$SERIAL" push zygisk-guard/build/arm64-v8a/companion_test /data/local/tmp/companion_test
adb -s "$SERIAL" shell /data/local/tmp/companion_test
adb -s "$SERIAL" shell su -c /data/local/tmp/companion_test
```

### 2. End-to-end backup & restore test

> **Warning:** This test overwrites internal and external data of `com.xayah.libnative.test` (user 0). Use a fresh install of the native test APK with no existing external data directory, and uninstall it afterward.

Install the app debug APK, app test APK, and native test APK, grant root access to the debug app, then run with `expectGuard=true` (module active) or `expectGuard=false` (module disabled after reboot):

```sh
marker=$(uuidgen | tr A-F a-f)
adb -s "$SERIAL" shell "run-as com.xayah.libnative.test sh -c 'echo $marker > consistency-fixture'"
adb -s "$SERIAL" shell am instrument -w -e disposableFixture "$marker" -e expectGuard true \
    -e class com.xayah.databackup.rootservice.AppConsistencyRootTest \
    com.xayah.databackup.test/androidx.test.runner.AndroidJUnitRunner
```

Optional test flags:
- `-e probeDelayMs 3000`: test launch blocking across multiple lease renewals.
- `-e expectGuardLoss true`: test mid-task companion disconnect handling (disconnect the companion during the 5-second pause printed by the runner).

## References

- [Zygisk API v4 header](https://github.com/topjohnwu/zygisk-module-sample/blob/7bb941ac8edfcffd1d23761e401c45ca95409dc1/module/jni/zygisk.hpp)
- [Magisk module format](https://topjohnwu.github.io/Magisk/guides.html)
