# BiteGuard AI — Tech Stack

## Language & Build
- **Kotlin** `2.2.10` — entire codebase, including pure-JVM modules
- **Android Gradle Plugin (AGP)** `9.5.2` with Gradle `9.6.0`
- **Version catalog**: `gradle/libs.versions.toml` (all dependency versions and plugin aliases live here)
- **Java compatibility**: source/target `VERSION_11`
- **minSdk** `30` (Android 11), **targetSdk** `37`

## UI
- **Jetpack Compose BOM** `2026.02.01` — declarative UI throughout; no XML layouts
- **Material 3** — adaptive color tokens, `ModalBottomSheet`, `AnimatedContent`, draw-phase `Canvas` animations
- **Lottie Compose** `6.7.1` — Guardian Robot animation (`res/raw/robot.json`)
- **Jetpack Navigation Compose** `2.9.0`

## Camera & OCR
- **CameraX** `1.7.0` (`camera-core`, `camera-camera2`, `camera-lifecycle`, `camera-view`) — lifecycle-bound preview and `ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST`
- **ML Kit Text Recognition v2** `16.0.1` — on-device LiteRT OCR with paragraph block clustering

## AI / Cloud
- **Google Gemini** via direct `HttpURLConnection` SSE client — no SDK dependency
  - Primary: `gemini-3.8-flash` → automatic fallback cascade: `gemini-3.5-flash-lite` → `gemini-2.5-flash`
  - Endpoint: `v1beta/models/{model}:streamGenerateContent?alt=sse`
  - 15,000 ms first-token timeout (TTFT); configurable per environment

## Persistence
- **Jetpack DataStore Preferences** `1.3.0` — reactive `Flow<UserDietaryProfile>`
- **SQLCipher Android** `4.20.0` + **AndroidX SQLite KTX** `2.7.1` — 256-bit AES full-database encryption via Android Keystore (`AES/GCM/NoPadding`)

## Dependency Injection
- **Koin** `4.1.0` (`koin-core`, `koin-android`, `koin-androidx-compose`) — reflection-free, module-based DI

## Concurrency & Serialization
- **Kotlinx Coroutines** `1.10.2` — structured concurrency; `Dispatchers.Default` for CPU/OCR/parsing, `Dispatchers.IO` for network/disk
- **Kotlinx Serialization JSON** `1.9.0` — lenient parsing of SSE chunks and truncated LLM JSON arrays

## Testing
- **JUnit 4** `4.13.2`
- **Kotlinx Coroutines Test** `1.10.2`
- **CashApp Turbine** `1.2.1` — `Flow` / `StateFlow` assertions
- **Koin Test** + **koin-test-junit4** `4.1.0`
- **Compose UI Test** (BOM-managed) — `ui-test-junit4`, Espresso `3.7.0`

## CI/CD
- **CircleCI** — config in `.circleci/config.yml`, `.circleci/deploy.yml`, `.circleci/rollback.yml`
- Release signing driven by environment variables: `RELEASE_KEYSTORE_PATH`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`

---

## Common Commands

```bash
# Assemble debug APK
./gradlew :app:assembleDebug

# Assemble release APK
./gradlew :app:assembleRelease

# Run all unit tests (Android modules use testDebugUnitTest; pure-JVM modules use :test)
./gradlew testDebugUnitTest :core:domain:test :core:model:test

# Run tests for a specific module
./gradlew :core:data:testDebugUnitTest
./gradlew :feature:scanner:testDebugUnitTest
./gradlew :feature:profile:testDebugUnitTest

# Run instrumented tests (requires connected device or emulator)
./gradlew :app:connectedAndroidTest

# Clean build
./gradlew clean
```

## Local Configuration
Add `GEMINI_API_KEY` to `local.properties` (never commit this file):
```properties
sdk.dir=/path/to/Android/Sdk
GEMINI_API_KEY=AQ.YourKeyHere
```
The app functions in fully offline mode if the key is absent.

## Debug Logcat Tags
Filter by `BiteGuardAI` to see all structured logs. Specific tags:
- `BiteGuardAI_Gemini` — model init, fallback cascade, streaming
- `BiteGuardAI_AuditRepo` — TTFT, timeout, offline fallback resolution
- `BiteGuardAI_ScannerVM` — intent/state transitions
- `BiteGuardAI_EdgeOCR` — ML Kit latency, thermal throttling
