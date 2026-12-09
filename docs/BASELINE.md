# Review Baseline

> Reproducible snapshot of the project's verification state, captured before an
> incremental refactor effort. This document is **public and sanitized**: it
> contains no credentials, no personal data, and no exploitable details.

## Repository state

| Item | Value |
|---|---|
| Branch / SHA | `main` @ `8f581404c2fc07e42487e8aecdff4c2ad93e3bd1` |
| Working tree | Clean (no uncommitted or untracked changes) |
| applicationId | `com.spentia.app` |
| versionName / versionCode | `2.5` / `16` |
| Room schema | version `20` (20 sequential migrations) |

The captured state matches the previously audited snapshot (v2.5, vc16,
Room v20, 53 `@Test` methods across 7 files) — no drift detected.

## Reproducible environment

- JDK: `temurin 17` (developed locally on Oracle JDK 17.0.1, CI uses Ubuntu's temurin)
- Gradle wrapper: `8.11.1`
- Android Gradle Plugin: `8.12.3` · Kotlin: `2.2.10` · Compose BOM: `2025.09.00`
- `compileSdk` / `targetSdk` / `minSdk`: `34` / `34` / `26`
- DI: Dagger Hilt `2.52` via KSP `2.2.10-2.0.2` · Room `2.8.2` · Robolectric `4.16` (unit tests)
- API keys are provided via `local.properties` / GitHub secrets and are **not**
  required for unit tests or a debug build.

## Verification commands and real results

| Command | Result | Notes |
|---|---|---|
| `./gradlew :app:testDebugUnitTest` | ✅ **53 tests, 0 failures** | Includes `PaymentCaptureTest` (Room in-memory + Robolectric) |
| `./gradlew :app:assembleDebug` | ✅ APK produced | Unsigned debug build (no release signing configured) |
| `./gradlew :app:lintDebug` | ❌ **FAIL — 1 error, 42 warnings** | First lint run in project history; CI does not run lint |

### Lint findings (recorded, intentionally not fixed)

- **1 error** — `AddExpenseTileService.kt`: deprecated
  `TileService#startActivityAndCollapse(Intent)` throws
  `UnsupportedOperationException` on `targetSdk 34`. The Quick Settings tile
  needs the `PendingIntent` overload. **Pre-existing functional bug.**
- **42 warnings** — grouped: `GradleDependency` 18 (outdated dependencies),
  `UseKtx` 10, `IconLauncherShape` 5, `MonochromeLauncherIcon` 2,
  `UnusedResources` 2, `UnusedAttribute` 2, `OldTargetApi` 1 (targetSdk 34 vs
  current), `SelectedPhotoAccess` 1, `ObsoleteSdkInt` 1.

## CI status

`.github/workflows/android-ci.yml` runs on every push to `main`:

- ✅ `testDebugUnitTest` — executed
- ✅ `assembleDebug` — executed
- ❌ `lintDebug` — **not executed** (why the tile error went unnoticed)
- ❌ No instrumented tests, no coverage report, no lint baseline

Coverage is **not measured** — test numbers above are method counts, not
percentages.

## Hygiene checks performed

- `git ls-files` audit: no keystores, `.jks`, secrets, `.env`, `local.properties`,
  logs, or user data files are tracked.
- QR images and preview HTML leftovers were previously removed from tracking
  and added to `.gitignore`.
- Debug APKs attached to GitHub Releases are unsigned debug builds — expected
  for a personal sideload project, to be addressed by the release pipeline task.

## Purpose

This baseline anchors an **incremental refactor** (tracked in `ISSUES.md`):
each future change is implemented on a dedicated branch, verified against
this baseline, and reviewed independently before merge. Nothing in this
commit modifies application behaviour.

## Known limitations

- Lint HTML report lives under `app/build/reports/` (build output, not tracked).
- `:app:lintDebug` currently fails the build if added to CI until the error is
  fixed or a lint baseline file is adopted.
- No automated check for `PendingIntent` correctness on device; the tile defect
  was identified statically.
