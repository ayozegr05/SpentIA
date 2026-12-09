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
- API keys are read from `local.properties` only (empty-string defaults when
  absent). The CI workflow does **not** inject GitHub Secrets; unit tests and
  the debug build do not require keys.

## Verification commands and real results

| Command | Result | Notes |
|---|---|---|
| `./gradlew :app:testDebugUnitTest` | ✅ **53 tests, 0 failures, 0 skipped** | Includes `PaymentCaptureTest` (Room in-memory + Robolectric); reproduced independently in an isolated worktree |
| `./gradlew :app:assembleDebug` | ✅ APK produced | Signed with the Android **debug** certificate (debug-signed ≠ release-signed); builds with no API keys present |
| `./gradlew :app:lintDebug` | ❌ **FAIL — 1 error + warnings** | As recorded during this review; CI does not run lint |

### Lint findings (recorded, intentionally not fixed)

- **1 error** — `AddExpenseTileService.kt`:
  `StartActivityAndCollapseDeprecated`. Per its code, the tile branches by API
  level: `PendingIntent` overload on API 34+, the deprecated `Intent` overload
  only below API 34. **The finding is diagnosed as static analysis on the
  legacy branch; it remains unresolved and is scheduled for F0-02.** No device
  or emulator smoke test was run during this review, so no claim is made about
  the end-to-end tile flow either way.
- **Warning counts differ between environments.** Local run: **1 error,
  42 warnings, 13 informational** (18 `GradleDependency`, 10 `UseKtx`,
  5 `IconLauncherShape`, 2 `UnusedResources`, 2 `UnusedAttribute`,
  2 `MonochromeLauncherIcon`, 1 `SelectedPhotoAccess`, 1 `OldTargetApi`,
  1 `ObsoleteSdkInt`). Independent isolated run: **1 error, 40 warnings,
  13 informational** (16 `GradleDependency`). The version-metadata lookups
  behind `GradleDependency` depend on each environment's cache/network, a
  probable contributor to the delta — not proven as the sole cause.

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
- CI uploads an `assembleDebug` artifact; an APK is attached to the GitHub
  Release for v45. Whether the released APKs come from that same artifact was
  not verified during this review, nor was their signature status.

## Purpose

This baseline anchors an **incremental refactor** (tracked in `ISSUES.md`):
each future change is implemented on a dedicated branch, verified against
this baseline, and reviewed independently before merge. Nothing in this
commit modifies application behaviour.

## Known limitations

- Lint HTML report lives under `app/build/reports/` (build output, not tracked).
- `:app:lintDebug` currently fails the build; per the private roadmap, F0-02
  must resolve the `StartActivityAndCollapseDeprecated` finding and F0-03
  adds lint to CI afterwards — a lint baseline file is not to be adopted to
  mask it.
- Lint `GradleDependency` counts are not reproducible across environments
  (a probable metadata cache/network effect, not a proven sole cause).
- No device or emulator smoke test was run for the Quick Settings tile during
  this review; the lint error is diagnosed as a static finding and remains
  unresolved pending F0-02.
