# BiteGuard AI — Product Overview

BiteGuard AI is a privacy-first Android app that helps shoppers with food allergies and dietary restrictions audit packaged food ingredient labels in real time.

## Core Problem
Food labels obscure allergens behind chemical synonyms (e.g., *Arachis Oil* for peanuts, *Sodium Caseinate* for dairy). Grocery stores often have poor connectivity. BiteGuard AI addresses both.

## Key Capabilities
- **Real-time OCR scanning** via CameraX + ML Kit v2 — detects ingredient text on-device with no internet required
- **AI-powered audit** via Google Gemini 3.8 Flash streaming SSE — streams `SAFE`, `CAUTION`, or `DANGER` verdicts token by token
- **Offline fallback** via `RuleBasedOfflineAuditEngine` — deterministic regex-based chemical-derivative matching when offline or when the AI times out (15s TTFT timeout)
- **Encrypted scan history** — SQLCipher 256-bit AES with Android Keystore-backed keys; no unencrypted data ever touches disk
- **Personalized profile** — FDA Major 9 allergens + 6 health goals (Halal, Vegan, Keto, etc.), persisted with Jetpack DataStore

## 3-Stage Scanning Flow
1. `LIVE_CAMERA` — viewfinder with ML Kit paragraph clustering
2. `SELECT_BLOCKS` — freeze-frame block picker; user selects ingredient text regions
3. `AUDIT_RESULT` — full verdict screen with streaming summary, flagged ingredients, and zoomable image

## Target Platform
Android API 30+ (Android 11+), `targetSdk = 37`. Requires camera permission; Gemini API key is optional (app runs fully offline without it).

## Medical Disclaimer
BiteGuard AI is a decision-support tool, not a medical device. It does not replace reading physical labels or consulting a doctor.
