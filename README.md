# 🚘 CarConnect

![Android](https://img.shields.io/badge/Android-35-3DDC84?style=for-the-badge&logo=android)
![Kotlin](https://img.shields.io/badge/Kotlin-100%25-7F52FF?style=for-the-badge&logo=kotlin)
![Jetpack Compose](https://img.shields.io/badge/Compose-Material_3-4285F4?style=for-the-badge&logo=android)

A modern Android 15 (minSdk 35) automation and vehicle diagnostics application designed to streamline your driving experience. CarConnect detects a connection to a designated vehicle's Bluetooth (such as a Subaru Crosstrek), automatically prepares your device for the commute, and periodically monitors your vehicle's 12V battery health and EVAP diagnostic trouble codes via an ELM327 / OBDLink Bluetooth adapter.

## ✨ Core Features

- 🔗 **Reliable Background Execution:** Utilizes Android 15's `CompanionDeviceManager` to reliably detect vehicle Bluetooth connections without violating strict background launch restrictions.
- 🔓 **Automated Wake & Auto-PIN Unlock:**
  - Employs Full-Screen Intents, `KeyguardManager`, and WakeLocks to wake the screen immediately when entering the vehicle.
  - Supports **Auto-PIN Unlock via Accessibility (`CarUnlockAccessibilityService`)**: toggle **"Auto-Unlock Lock Screen"** ON in the in-app Settings and enter your PIN (persisted locally on-device in Preferences DataStore) so the app automatically enters your PIN on the lock screen when connecting to your car.
- 🗺️ **App Orchestration:** Automatically dispatches media play intents directly to Spotify and brings Waze to the foreground for immediate, hands-free navigation.
- 🔊 **Auto Bluetooth Media Volume:** Automatically raises Bluetooth A2DP media volume to your configured target (default `100%`, configurable `50%–100%` in Settings) once car audio routing connects—without ever blasting the phone speaker.
- 🔋 **OBD-II 12V Battery & EVAP Monitoring:**
  - Connects to a paired ELM327 / OBDLink Bluetooth Classic adapter over RFCOMM (`SPP_UUID`) with fast connection and command timeouts.
  - Reads 12V battery voltage (`ATRV` with OBD-II PID `0142` fallback), estimates state-of-charge percentage, and classifies battery health (`HEALTHY_GREEN`, `WARNING_YELLOW`, `LOW_RED`, `CRITICAL_FLASHING_RED`).
  - Scans stored Diagnostic Trouble Codes (Mode `03`) and automatically clears EVAP emissions codes (`P0440`–`P0457`) via Mode `04`.
  - Runs periodic background checks while connected to the car (configurable interval in minutes) or on-demand via the **"Check Engine & Battery Now"** button.
- 🔔 **Dynamic Colorized Status Notification:** Updates the foreground service notification with real-time battery voltage, percentage, EVAP clear status, and health-based colorization (including a 5-second critical red alert flash when battery charge drops below 30%).
- ⚡ **Quick Settings Tiles & Resizable 2×1 Home Screen Widget:** Control the app directly from the Android notification shade or your phone/tablet home screen without opening the app:
  - **Music & Maps Tile (Music Note + Map Pin Icon):** Toggles auto-opening Spotify and Waze on vehicle connection (Default: ON).
  - **OBD-II Monitor Tile (Check Engine + Battery Icon):** Toggles periodic OBD-II battery health and EVAP scanning (Default: ON).
  - Turning **both** tiles OFF completely disables the background car service.
  - Includes a **resizable 2×1 Home Screen Widget** (`horizontal|vertical`) that scales cleanly on larger tablet screens.
- 📋 **Built-in Diagnostic Logs:** Captures detailed in-app logs for Bluetooth pairing, ELM327 AT/OBD command traces, battery health calculations, and DTC scans with one-tap clipboard export.
- 🎨 **Modern UI/UX:** Built entirely with Jetpack Compose (Material 3), featuring a permissions onboarding flow, manual OBD diagnostic card, configurable OBD settings sheet, dynamic adaptive launcher icons, and a theme-aware splash screen.

## 🛠️ Tech Stack

- **Language:** 100% Kotlin
- **UI Toolkit:** Jetpack Compose (Material 3)
- **Concurrency:** Kotlin Coroutines & Flows
- **Local Storage:** Preferences DataStore (`CarDevicePreferences`, `ObdSettingsRepository`)
- **System APIs:** `CompanionDeviceManager`, `BluetoothManager` / RFCOMM Sockets (`BluetoothSocket`), `NotificationManager`, `PowerManager`, `UsageStatsManager`

## 🚀 Future Improvements (Roadmap)

- **Dynamic Device Profiles:** Introduce configurable profiles to execute different automation routines depending on which specific Bluetooth device connects (e.g., launching different apps for different vehicles).
- **Custom Media Integration:** Replace the hardcoded Spotify launch with a user-selectable media preference (e.g., Spotify, YouTube Music, Apple Music, Pocket Casts).
- **Selectable Navigation Provider:** Allow users to choose their preferred navigation app to launch on connection (e.g., Waze, Google Maps, Sygic) via the settings UI.
- **Expanded OBD-II Telemetry History:** Persist historical battery voltage trends and DTC scan history across trips.
