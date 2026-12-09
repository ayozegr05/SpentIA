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

- Gradle wrapper: `8.11.1` (its embedded Kotlin `2.0.20` is unrelated to the
  project's Kotlin plugin version below)
- Android Gradle Plugin: `8.9.0` · Kotlin: `2.0.21` · KSP: `2.0.21-1.0.27`
- Compose BOM: `2024.12.01` (resolves Compose UI `1.7.6`, Material3 `1.3.1`)
- Room `2.6.1` · Dagger Hilt `2.51.1` · Robolectric `4.13` (unit tests)
- `compileSdk` / `targetSdk` / `minSdk`: `34` / `34` / `26`
- JDK: local development uses Oracle JDK `17.0.1`; CI is configured for
  Temurin 17.
- API keys are provided via `local.properties` / GitHub secrets and are **not**
  required for unit tests or a debug build.

## Verification commands and real results

| Command | Result | Notes |
|---|---|---|
| `./gradlew :app:testDebugUnitTest` | ✅ **53 tests, 0 failures, 0 skipped** | Includes `PaymentCaptureTest` (Room in-memory + Robolectric); reproduced independently in an isolated worktree |
| `./gradlew :app:assembleDebug` | ✅ APK produced | Unsigned debug build (no release signing configured); builds with no API keys present |
| `./gradlew :app:lintDebug` | ❌ **FAIL — 1 error + warnings** | First lint run in project history; CI does not run lint |

### Lint findings (recorded, intentionally not fixed)

- **1 error** — `AddExpenseTileService.kt`:
  `StartActivityAndCollapseDeprecated`. The tile already dispatches correctly
  by API level: `PendingIntent` overload on API 34+, the deprecated `Intent`
  overload only below API 34. **The error is a static-analysis finding on the
  legacy branch — the version guard prevents invoking it on Android 14+, so
  no functional defect has been demonstrated** (no on-device smoke test has
  been run either way).
- **Warning counts are environment-dependent.** Local run: **42 warnings**
  (18 `GradleDependency`, 10 `UseKtx`, 5 `IconLauncherShape`, 2 `UnusedResources`,
  2 `UnusedAttribute`, 2 `MonochromeLauncherIcon`, 1 `SelectedPhotoAccess`,
  1 `OldTargetApi`, 1 `ObsoleteSdkInt`). Independent isolated run: **40
  warnings + 13 informational**. `GradleDependency` results vary with the
  version metadata available to each environment — the count is indicative,
  not stable.

## CI status

`.github/workflows/android-ci.yml` runs on **push to `main` and on every
pull request**:

- ✅ `testDebugUnitTest` — executed
- ✅ `assembleDebug` — executed
- ❌ `lintDebug` — **not executed** (why the lint error went unnoticed)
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
- `:app:lintDebug` currently fails the build if added to CI until the
  `StartActivityAndCollapseDeprecated` finding is resolved or a lint baseline
  file is adopted.
- Lint `GradleDependency` counts are not reproducible across environments
  (network/cache dependent).
- No device or emulator smoke test exists for the Quick Settings tile; the
  lint error is resolved as a static finding only.
