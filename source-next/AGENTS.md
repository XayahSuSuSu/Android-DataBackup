# Repository Guidelines

## Jetpack Compose Skills
Before answering or editing Compose/Android UI code, consult the relevant skill under `.codex/skills/jetpack-compose/` and any referenced files in its `references/` directory:
- `.codex/skills/jetpack-compose/adaptive/SKILL.md`
- `.codex/skills/jetpack-compose/migration/migrate-xml-views-to-jetpack-compose/SKILL.md`
- `.codex/skills/jetpack-compose/theming/styles/SKILL.md`

## Project Layout & Commands
Keep the three Gradle modules (`:app`, `:hiddenapi`, `:native`) managed via `gradle/libs.versions.toml`:
- `app/`: Compose UI, services, AIDL, resources, translations.
- `hiddenapi/`: wrappers for hidden Android APIs.
- `native/`: JNI/CMake native layer and Rustic bridge (`src/main/jni`) plus Kotlin bindings (`src/main/kotlin`).
- `zygisk-guard/`: optional Zygisk module packaged via Gradle.

Commands (from repository root):
- `./gradlew assembleDebug` — build debug artifacts for all modules.
- `./gradlew :app:installDebug` — install debug APK to a connected device/emulator.
- `./gradlew test` / `./gradlew :<module>:testDebugUnitTest` — run temporary JVM unit tests (`src/test`).
- `./gradlew connectedAndroidTest` — run temporary instrumentation tests (`src/androidTest`).
- `./gradlew lint` — run Android lint checks.
- `./gradlew :app:packageZygiskGuard` — package the Zygisk Guard module zip.
- `cargo test --locked --manifest-path native/src/main/jni/rustic/Cargo.toml` — run Rustic bridge Rust tests.

## Architecture & State
Organize `app/` by responsibility with backend subpackages only for backend-specific logic:
- `data/`: repositories for data access, selections, and process orchestration (e.g., `RusticRepository`, `BackupProcessRepository`, `RestoreRepository`).
- `entity/`: shared business models (`backup`, `restore`, `rustic`); keep Room models in `database.entity`. Keep Rustic wire/manifest models at the backend boundary—never import them into shared selection or restore UI/models.
- `service.backup` / `service.restore`: concrete Helpers (`archive` and `rustic` subpackages for backend specifics; share backend-neutral Android install/provider helpers).
- `rootservice/`: privileged service lifecycle, Binder entry points, and callback/parcel conversion. Never move operations across process or permission boundaries unintentionally.
- `feature/`: screens, `BaseViewModel` subclasses, and page-local `UiState`; shared UI goes in `ui.component`, and backend-specific backup progress screens live in `feature/backup/{archive,rustic}`.
- `util/`: cross-feature utilities (not backup/restore orchestration).

Design constraints:
- Add interfaces only at real substitution boundaries (e.g., `BackupHelper`, `RestoreHelper`). Avoid forwarding-only Coordinator/Gateway/Provider layers, catch-all `Models.kt` files, and one-file-per-trivial-type splits.
- Expose read-only `Flow`/`StateFlow` with explicit public types and private `_foo` backing fields; update via named operations. Use Arrow optics for nested updates and `copy` for flat updates.
- Scope `RestoreRepository` to its restore navigation entry and children (never a global singleton). Prepare an immutable execution request and consume it once so recreation never replays writes.
- Rethrow `CancellationException`. Preserve task serialization and report completed, skipped, failed, and unprocessed items distinctly.
- Add backend implementations only when functional—no no-op stubs or forced cross-backend snapshot APIs.

## Kotlin Style & Naming
- **Line width**: max 150 characters.
- **Visibility**: avoid `internal` whenever possible; prefer `private` or default (`public`) visibility unless module-level restriction is specifically needed.
- **Null safety & booleans**: never use `!!` outside original AOSP code; prefer `.not()` over prefix `!` where possible.
- **Braces**: required on every `if`/`else`/`for`/`while`/`do-while` body with contents on indented lines. Exception: a single-line `if` assignment within 150 chars. Use `} else if (...) {`.
- **Named arguments**: use named arguments for multi-argument Kotlin calls/constructors (especially same-type args, booleans, or `null`). Never mix positional and named arguments in one call; put one argument per line when multi-line; keep trailing lambdas outside parentheses. Use positional arguments only where Kotlin disallows names (e.g., Java methods).
- **Opt-ins**: declare experimental API opt-ins in module Gradle `compilerOptions`, not source-level `@OptIn`.
- **Naming**: `mFoo` for stored instance dependencies/internal held objects; `_foo` for mutable Flow backing fields; boolean names as predicates (`is`/`has`/`can`); descriptive verb prefixes (`get`, `load`, `read`, `serialize`/`deserialize`, `start`/`restore`, `validate`, `toXxx`); Compose UI functions as `PascalCase` noun phrases named for domain scope; Android snake_case for resources.
- **Error handling & logging**: prefer `runCatching` over `try/catch` when equivalent (always rethrow `CancellationException` before fallback; keep `try/finally` for cleanup and `try/catch` for distinct exception types). Use class/object `TAG` + `LogHelper`; never log repository passwords, private records, or full restore requests.
- **AIDL**: keep each method declaration on a single line (exempt from the 150-character line width limit).
- Follow upstream/source conventions for Rust, AOSP stubs, vendored libraries, and generated code.

## Compatibility & Native
- Preserve configuration keys, JSON/enum wire names, manifest versions, directory layouts, Room schemas, and snapshot IDs. Pin wire names explicitly when renaming serialized properties.
- Preserve restore order, user IDs, partial failure handling, ownership/permission/SELinux repair, and cleanup on both success and failure.
- For JNI changes, update Kotlin declarations, JNI exported symbols/class descriptors, linker export maps (kept as linker dependencies for incremental relinks), call sites, and JNI tests together.

## Testing
- **Temporary tests only**: JVM (`src/test`, JUnit4) and instrumentation (`src/androidTest`, AndroidX JUnit/Espresso) test classes, fixtures, and helpers are verification tools—remove them before delivery/commit. Keep permanent Rust `#[cfg(test)]` tests.
- **Production APIs only**: do not widen visibility, expose internal state, or add callbacks, default arguments, or no-ops solely for tests.
- Write temporary tests when changing backup/restore logic, root-service behavior, database models, or JNI boundaries. Use disposable data/devices for destructive restore tests; root integration tests require an authorized debug app on a rooted device.
- After cross-layer changes, run module unit tests, `assembleDebug`, `lint`, and Rust `cargo test` (plus Native instrumentation tests for JNI renames when a device is available).
- Report exact check outcomes and any unavailable/skipped validations explicitly—compilation is not proof of a device round-trip, and removing temporary tests does not imply they passed.

## Commits & PRs
- Use concise imperative subjects with scope/tag (e.g., `[Next] feat: ...`) and link issues when applicable (`(#453)`).
- Include in PRs: change summary, affected modules (`app`/`hiddenapi`/`native`/`zygisk-guard`), test/device notes, and screenshots for UI changes.
