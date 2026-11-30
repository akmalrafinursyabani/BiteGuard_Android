# BiteGuard AI — Project Structure

## Module Map

7 Gradle modules following Clean Architecture. Dependency flow: `:app` → `:feature:*` → `:core:domain` ← `:core:data`. Features **never** depend on `:core:data` directly.

```
BiteGuardAI/
├── app/                        # Composition root & shell
├── core/
│   ├── model/                  # Pure Kotlin JVM — shared domain models
│   ├── domain/                 # Pure Kotlin JVM — interfaces, use cases, offline engine
│   ├── data/                   # Android lib — data-layer implementations
│   └── ui/                     # Android lib — shared Compose theme & components
├── feature/
│   ├── scanner/                # Android lib — camera, OCR, 3-stage scan flow
│   └── profile/                # Android lib — allergen config, scan history
├── gradle/
│   └── libs.versions.toml      # Version catalog (single source of truth for versions)
├── .circleci/                  # CI/CD pipeline configs
├── .artifacts/                 # Design assets & technical documentation
├── build.gradle.kts            # Root build file (plugin declarations only)
├── settings.gradle.kts         # Module includes & repository config
├── gradle.properties           # Gradle JVM/build flags
└── local.properties            # SDK path & GEMINI_API_KEY (not committed)
```

## Module Details

### `:app`
**Package**: `com.example.biteguardai`
```
src/main/java/com/example/biteguardai/
├── BiteGuardApplication.kt     # Koin start (allBiteGuardModules)
├── MainActivity.kt             # Single activity, navigation host
├── MainViewModel.kt            # App-level state (onboarding, language, theme)
└── ui/onboarding/
    └── OnboardingScreens.kt    # 2-step onboarding (Welcome + Pick Allergies)
```

### `:core:model`
**Package**: `com.biteguard.core.model` | **Type**: Pure Kotlin JVM
```
BiteGuardModels.kt              # All domain models in one file:
                                #   UserDietaryProfile, Allergen (enum), HealthGoal (enum)
                                #   AuditVerdict, SafetyLevel (enum), FlaggedIngredient
                                #   Severity (enum), StreamState (sealed interface)
                                #   PartialAuditVerdict, AuditErrorKind (enum)
                                #   UserFeedback (enum), TelemetryEvent
```

### `:core:domain`
**Package**: `com.biteguard.core.domain` | **Type**: Pure Kotlin JVM
```
repository/
├── AuditRepository.kt          # Interface: performLabelAudit, evaluateOfflineOnly, etc.
└── ProfileRepository.kt        # Interface: profileFlow, updateProfile
engine/
└── OfflineAuditEngine.kt       # Interface + RuleBasedOfflineAuditEngine (precompiled regex)
usecase/
├── AuditLabelUseCase.kt
├── EvaluateOfflineLabelUseCase.kt
├── ExtractHighlightTermsUseCase.kt
├── FilterScanHistoryUseCase.kt
└── SubmitAuditFeedbackUseCase.kt
di/
└── CoreDomainModule.kt         # Koin module
```

### `:core:data`
**Package**: `com.biteguard.core.data` | **Type**: Android lib
```
ai/
├── GeminiStreamDataSource.kt   # Direct SSE client with model fallback cascade
└── DefensiveVerdictParser.kt   # Lenient incremental + final JSON/Markdown parser
audit/
└── AuditRepository.kt          # DefaultAuditRepository (TTFT timeout, cloud+offline merge)
db/
└── EncryptedAuditDatabase.kt   # SQLCipher + Android Keystore AES/GCM
profile/
└── ProfileRepository.kt        # DataStoreProfileRepository
di/
└── CoreDataModule.kt           # Koin module
```

### `:core:ui`
**Package**: `com.biteguard.core.ui` | **Type**: Android lib
- `BiteGuardAITheme` — Light / Dark / Ultra High-Contrast Material 3 theme
- `BiteGuardAccordion`, `ZoomableImageDialog`, `RadialModernAnimatedBackground`
- Lottie robot component, localization helpers
- Shared safety signage (color + icon pairings for SAFE / CAUTION / DANGER)

### `:feature:scanner`
**Package**: `com.biteguard.feature.scanner` | **Type**: Android lib
```
EdgeTextAnalyzer.kt             # CameraX ImageAnalysis — ML Kit OCR, thermal throttling
LabelImageEncoder.kt            # Bitmap → JPEG (768px cloud) / WebP (480px thumbnail)
ScannerViewModel.kt             # MVI: ScannerState + ScannerIntent, 3-stage flow
ScannerScreen.kt                # Compose UI for all 3 stages
di/FeatureScannerModule.kt      # Koin module
```

### `:feature:profile`
**Package**: `com.biteguard.feature.profile` | **Type**: Android lib
```
ProfileViewModel.kt             # Allergen/goal toggle, scan history, bulk delete
ProfileAndHistoryScreens.kt     # DietaryProfileScreen + ScanHistoryScreen
di/FeatureProfileModule.kt      # Koin module
```

## Key Architecture Rules

- **Dependency inversion**: `:feature:*` and `:core:data` import `:core:domain` interfaces; `:core:data` implements them. Features must not import `:core:data`.
- **Pure JVM modules**: `:core:model` and `:core:domain` have zero Android framework imports. `Bitmap` encoding happens in `:feature:scanner` before crossing the domain boundary.
- **DI wiring**: All Koin modules are assembled in `BiteGuardApplication` via `allBiteGuardModules` (`coreDomainModule`, `coreDataModule`, `featureProfileModule`, `featureScannerModule`, `appModule`). Feature modules declare their own Koin modules.
- **MVI pattern**: ViewModels expose a single `StateFlow<ScreenState>` and accept sealed `Intent` classes. No mutable state leaks out of the ViewModel.
- **Dispatchers convention**: CPU-bound work (OCR, bitmap encoding, parsing) → `Dispatchers.Default`; I/O (network, DB) → `Dispatchers.IO`. Never block the main thread.
- **Logging**: All `Log.*` calls are gated on `BuildConfig.DEBUG` and use the `BiteGuardAI_*` tag prefix.
- **Secrets**: `GEMINI_API_KEY` lives in `local.properties` only. Release signing credentials come from environment variables, never from committed files.
