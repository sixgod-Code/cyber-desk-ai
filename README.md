# Cyber Desk AI — Gemini Desk & Muse Desk

> Turn any spare Android phone (especially an IPS LCD phone with bypass charging) into a **7×24 Vector/EMO-style glowing cyber-eyes AI desk companion** — zero extra ESP32 hardware required.

Two standalone, lightweight Kotlin Android apps sharing a common 60fps glowing-eyes UI & duplex audio library (`:cyber-ui`):

| App | Package | AI Engine & Wire Protocol | Theme |
| :--- | :--- | :--- | :--- |
| **Gemini Desk** | `com.sixgod.geminidesk` | Google `BidiGenerateContent` WebSocket (`v1beta`, `gemini-live-1`), 16 kHz mic → 24 kHz audio, built-in Google Search & live transcription | Cyber Cyan (`#00E5FF`) |
| **Muse Desk** | `com.sixgod.musedesk` | Full Kotlin port of Meta's open-source [`meta/muse-gadget-sdk`](https://github.com/meta/muse-gadget-sdk): Android BLE Peripheral GATT Server (Protocol v5 Community Mode, P-256 ECDH + HKDF-SHA256 + AES-256-GCM) + `api.muse.ai` REST + `Noise_XX_25519_AESGCM_SHA256` WebSocket + 24 kHz NDJSON voice | Cyber Violet-Mint (`#A78BFA` / `#34D399`) |

---

## Highlights

- **Vector / EMO Minimalist Cyber Eyes (`:cyber-ui`)**: Pure `#000000` background, hardware-accelerated layered neon glow, organic random blinking & micro-saccades, 8 expressive states (`IDLE`, `WAKING`, `LISTENING`, `THINKING`, `SPEAKING`, `HAPPY`, `PAIRING`, `ERROR`), plus a 7-bar audio-RMS voice equalizer.
- **Full-Duplex Speakerphone Audio (`DuplexAudioEngine`)**: `VOICE_COMMUNICATION` capture with hardware `AcousticEchoCanceler` + `NoiseSuppressor` + `AutomaticGainControl`, instant `AudioTrack` flush for real-time voice/tap barge-in.
- **Smart Quota Protection**: Tap screen to wake, interrupt anytime by speaking or tapping, and automatic silence timeout (configurable 10–120s, default 25s) that cleanly closes the live stream and glides back to idle blinking.
- **7×24 Desk Kiosk Friendly**: Forced immersive landscape, `FLAG_KEEP_SCREEN_ON`, optional idle brightness dimming, zero hardcoded secrets.

---

## Gesture Controls (Both Apps)

| Gesture | When Idle | During Active Voice Session |
| :--- | :--- | :--- |
| **Single Tap** | Wake up & start real-time voice session (or BLE pairing if Muse is unpaired) | Instant manual barge-in when AI is speaking |
| **Double Tap** | Trigger `^ ^` happy pet reaction | End session cleanly & return to idle blinking |
| **Long Press / Top-Right `⚙`** | Open Settings (API Key / Muse Pairing / Silence Timeout / Voice / Subtitles / Dim) | Open Settings or end session |

---

## Quick Start

### 1. Download Prebuilt APKs
Grab `GeminiDesk-v1.0.0.apk` and `MuseDesk-v1.0.0.apk` from the **[Releases](https://github.com/sixgod-Code/cyber-desk-ai/releases)** page, or build from source below.

### 2. Setup **Gemini Desk**
1. Get a free or paid Gemini API Key from [Google AI Studio](https://aistudio.google.com/).
2. Long-press the screen (or tap `⚙`) → paste API Key → Save.
3. Tap anywhere on the eyes to talk (supports `gemini-live-1`, default voice `Fola`, Google Search enabled).

### 3. Setup **Muse Desk** (Two Options)
- **Option A — One-time BLE Pairing (30s, standalone Wi-Fi forever after)**:
  1. Generate a personal SDK token (`mgst_...`) at `https://gadgets.muse.ai/settings/sdk-tokens` and enter it in Muse Desk Settings.
  2. Enable Bluetooth on the desk phone and tap the screen to start BLE advertising (`MuseGadget-OPPO`).
  3. On a **second phone** running the official Muse app: `Settings → Devices → Developer mode → Allow community devices` → pair with `MuseGadget-OPPO`.
  4. Once provisioned, Bluetooth is no longer needed; Muse Desk connects directly over Wi-Fi via `api.muse.ai` + `Noise_XX_25519_AESGCM_SHA256`.
- **Option B — Import Linux `musegadget` `config.json`**:
  - Long-press → **Import Linux `config.json`** and paste your existing paired credentials JSON.

---

## Project Architecture

```text
desk-ai-apps/
├── cyber-ui/        # Shared 60fps CyberEyesView, DuplexAudioEngine, DeskKioskHelper
├── gemini-desk/     # Standalone Gemini Live Android app (BidiGenerateContent v1beta)
└── muse-desk/       # Standalone Muse Gadget Android app (BLE v5 + Noise XX + 24kHz Voice)
```

## Build from Source

Requires JDK 17, Android SDK (`compileSdk 35`, `minSdk 26`), and Gradle 8.10+.

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
gradle :gemini-desk:assembleDebug :muse-desk:assembleDebug
```

## License

Apache License 2.0 — see [LICENSE](LICENSE).
