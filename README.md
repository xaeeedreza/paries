# Paries · پریس v4.0

Cross-platform autonomous voice & desktop/mobile robot powered by Gemini Live API (`gemini-4-live` + `gemini-transcribe-live-1` + circuit-breaker Vision fallback).

## Platforms

| Platform | Stack | Highlights |
| --- | --- | --- |
| **Windows** (`windows/`) | C# WPF · .NET 10 | 37 tools, Live Blender Bridge v2 (`127.0.0.1:9879`), Draggable Floating Orb + PiP + H.264 MP4 Screen Recorder, Single-Instance App Guard, DPAPI Vault, Proactive GoAway Auto-Rotation |
| **Android** (`android/`) | Kotlin · Jetpack Compose | Outside-app persistent **Floating Orb** (`SYSTEM_ALERT_WINDOW` + `ForegroundService`), Voice Changer (6 voices), MP4 Screen Recorder (`MediaProjection`), Mini PiP corner preview, Accessibility touch/swipe/type, Keystore Vault |
| **macOS** (`macos/`) | Swift · SwiftUI · XcodeGen | `MenuBarExtra` + Floating `NSPanel` Orb, `AVAudioEngine` AEC, `osascript` + single-instance `NSWorkspace`, `screencapture` video/photo, Keychain Vault |
| **iOS** (`ios/`) | Swift · SwiftUI · XcodeGen | HarmonyOS Liquid Glass UI, `AVAudioSession` background audio keep-alive toggle, `ReplayKit` screen recorder, **App Intents / Action Button / Shortcuts**, Keychain Vault *(unsigned `.ipa` — requires sideloading/Xcode signing; iOS sandbox restricts third-party system-wide floating overlays)* |

## Architecture & Resilience (`shared/f32_paries_ledger.json`)
- **Proactive `GoAway` Rotation** on both Track A (`gemini-4-live`) and Track B (`gemini-transcribe-live-1`) + stale `ResumptionHandle` clearing.
- **Vision Cooldown Circuit-Breaker** (`60s` per failing model, `6.5s` timeout) eliminating 37s stalls.
- **Parrot Loop Guard** (`>=72%` token-overlap suppression) + `420ms` acoustic echo tail.
- **Canonical Cross-Platform Schema:** `shared/paries_protocol.json`.
- **Blender Live Bridge v2:** `windows/blender_bridge/paries_bridge_autostart.py` with auto `OBJECT`-mode recovery, `list_objects_detail`, `undo`/`redo`, `screenshot_viewport`.
- **Zero-Secret CI:** Bring your own `GEMINI_API_KEY` inside each platform's encrypted vault (DPAPI / Keystore / Keychain).
