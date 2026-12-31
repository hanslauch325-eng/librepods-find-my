# LibrePods × ColorOS 16/17 Integration – Technical Documentation & Handoff

**As of 2026-12-31** · This handoff documents the native ColorOS 16/17 integration, Google Find Hub Xposed integration, COUI 17 Jetpack Compose fallbacks, and the COUI 17 & Classic home-screen widgets including all latest changes after `54135bf`.

### Changes Since the 2026-12-24 Handoff

| Revision | Changes & Entry Points |
| --- | --- |
| `a7f5e82`, `15fa8f3` | ColorOS & Find My integration; charging case sound toggle via `CaseChargingSoundsCard` and `CaseChargingSoundsController`. Charging sounds, locator sound, and Owner Keep-Alive ping are separated. |
| `aad881d` | GitHub Actions uploads individual APKs with `archive: false`. Play build remains a separate AAB. |
| `2784553` | Find My Nearby Finding and locator sounds for Case & Buds, Left-Behind alerts with Safe Zones, ColorOS screens, and Workout Fluid Cloud live alert. |
| `7132dd1`, `85e013b` | UI refinements and virtual microphone (`VirtualMicManager`, reconnect after ACL switch), BLE scanning, local Bluetooth address resolution, and Shizuku head tracking (`PrivilegedShell`, `HeadTrackerUserService`). |
| `d83f58e`, `2787c1a` (`v1.1`) | Firmware version checker (`AirPodsFirmwareChecker`, `VersionInfoScreen`), ColorOS Find My parity, Shizuku Phase 2, `LeftBehindMonitor` & Owner Keep-Alive improvements. |
| `d35f36d` (`v1.2`) | **Google Find Hub Xposed integration** (`xposed/findhub/`), **Camera Control** re-enabled across all devices, Bluetooth stack PSM 31 patch (`Customize Transparency Mode` & `Hearing Aid` including Balance), swipe-to-dismiss on the bottom popup, Case low-battery alert raised to 20%, multi-device A2DP stability fixes, "Native Integration" section in `AppSettingsScreen.kt`. |
| `5c4992b` (`v1.2.1`) | **High Quality Two-Way Audio**: post-call stereo recovery (`schedulePostCallStereoReconnect` + auto media resume), proximity screen-off block (`DisplayPowerProximityStateController` + `PowerManagerService` in `VoipPlaybackRoute.kt`), 2nd-call SCO fallback fix (`ringings` map). "Toggle Charging Case Sounds" gated on recovered iCloud keys. Exact out-of-ear A2DP disconnect & reconnect block until `IN_EAR` or `IN_CASE`. |
| `d6e7e19`, `54135bf` | Full README overhaul; native ColorOS integration scoped explicitly to **ColorOS 16 & 17**. |
| Latest (`2026-12-31`) | **Continuous Charging Case sound loop** until manual stop (red X) + `warmUp()` preemption & 2s stale-GATT self-healing watchdog (`CaseSoundPlayer.kt`). **6 home-screen widgets** (2 classic + 4 new **COUI 17 widgets** including 4×2 Control Center & 2×2 Compact Card). Reliable bottom popup trigger for both ColorOS & standard popups. **All source code comments** across `:app`, `:core`, and `:findmy` standardized to English. |

**Device Status:** Both **FOSS Debug** (`app-foss-debug.apk`) and **FOSS Release** (`app-foss-release.apk`) plus `:core:testDebugUnitTest` built cleanly on 2026-12-31, and the Debug APK is installed on the test device via `adb install -r -d`.

---

## 1. System Context & Target Architecture

- **Test Device:** OPPO CPH2841 (rooted, ColorOS 16/17), AirPods Pro 3
- **Xposed Framework:** LSPosed / Vector (API 102, `libxposed` API)
- **My Devices (`com.heytap.mydevices`):**
  - **CN Build (`17.25.10`):** Includes `AirpodsSettingActivity`, `AirpodsSettingMiddleActivity`, `AirpodsDiscoveryActivity`, and `AirpodsManager` → enables **100% native ColorOS 16/17 UI injection** directly into the system AirPods settings page.
  - **Global Build (`17.25.30`):** Does not ship the AirPods pages → automatic fallback to our **1:1 COUI 17 Jetpack Compose UI** (`ColorOsAirPodsSettingsActivity`, `ColorOsFeatureActivity`, `ColorOs17BottomPopup`).
- **Native Integration Toggles in LibrePods (`AppSettingsScreen.kt`):**
  - **Native ColorOS Integration (ON):** Uses native ColorOS 16/17 bottom popups (with swipe-to-dismiss), Fluid Cloud Live Alert, SystemUI Volume Panel tiles, L/R/Case battery in Bluetooth/QS, and suppresses the LibrePods persistent battery notification and LibrePods island.
  - **Native ColorOS Integration (OFF):** Restores standard LibrePods behavior (custom popups, island, persistent notification).
  - **Google Find Hub Integration (ON):** Exposes AirPods directly inside Google Find Hub (`com.google.android.apps.adm`) with location, Play Sound (Case & Buds), and Nearby Finding (requires Find Hub in LSPosed scope).
  - **Hide app icon from system launcher:** Hides LibrePods from the system launcher (`LauncherAlias` + hooks in `com.android.launcher` and `system_server`), while remaining accessible from LSPosed/Vector (`MODULE_SETTINGS`).

---

## 2. Architecture & Inter-Process Communication (IPC)

LibrePods runs in its own process (`me.kavishdevar.librepods`), while hooks run inside system processes (`com.android.bluetooth`, `com.heytap.mydevices`, `com.heytap.mydevices:ui`, `com.android.systemui`, `com.oplus.wirelesssettings`, `com.oplus.melody`, `com.heytap.accessory`, `com.android.launcher`, `com.google.android.apps.adm`, `system_server`).

```text
┌────────────────────────────────────────────────────────────────────────────┐
│ LibrePodsService (me.kavishdevar.librepods)                                │
│  • AppleDevice (L2CAP/AACP + BLE)                                          │
│  • ColorOsDeviceRegistry:                                                  │
│     - 2s Heartbeat + colorOsForceSyncFlow -> RemotePreferences(PREFS)      │
│     - BroadcastReceiver(ACTION_COLOROS_CONTROL) -> AACP / Settings / Sync  │
│     - Broadcasts back to com.heytap.mydevices:                             │
│         COLOROS_HEAD_POSE, COLOROS_GESTURE_RESULT,                         │
│         COLOROS_RECORDINGS_UPDATED, COLOROS_FINDMY_UPDATED                 │
│  • FindHubServiceBridge <-> com.google.android.apps.adm (FindHubHooks)     │
└─────────────────────────┬──────────────────────────────▲───────────────────┘
                          │ LSPosed RemotePreferences    │ Broadcasts
                          │ ("librepods_coloros")        │ (ACTION_COLOROS_CONTROL)
                          ▼                              │
┌────────────────────────────────────────────────────────────────────────────┐
│ Hooked System Processes (ColorOsHost / FindHubHooks / VoipPlaybackRoute)   │
│  • com.android.bluetooth      -> ColorOsBluetooth + PSM 31 / Stage-2 hooks │
│  • com.heytap.mydevices       -> ColorOsHooks, ColorOsPanel, ColorOsCapsule│
│  • com.heytap.mydevices:ui    -> ColorOsNativeBluetoothPrefs,              │
│                                  ColorOsNativeSubpages, ColorOsPoster      │
│  • com.oplus.wirelesssettings -> ColorOsPanel (AirPods routing & flags)    │
│  • com.android.systemui       -> ColorOsSystemUi (Volume panel, QS, AOD)   │
│  • com.google.android.apps.adm-> FindHubHooks (Google Find Hub injection)  │
│  • system_server              -> ColorOsLauncherHide, VoipPlaybackRoute    │
└────────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Complete File Overview

### A. Xposed Hooks (`android/app/src/main/kotlin/me/kavishdevar/librepods/xposed/`)

| File | Role & Key Responsibilities |
| --- | --- |
| `coloros/ColorOsPodsState.kt` | Data model (`ColorOsPodsState`) + JSON codec for all IPC-shared values (`cycleMask`, `capsuleTriggerTime`, `findMyItemsJson`, `recordingsList`, `highQualityTwoWay`, `adaptiveStrength`, `tr*`, `eq*`, etc.). |
| `coloros/ColorOsDeviceRegistry.kt` | Bridge in the LibrePods process: publishes `LIVE_STATE` (2s heartbeat + immediate `colorOsForceSyncFlow`), handles `ACTION_COLOROS_CONTROL`, controls AACP/ATT/Settings/FindMy sync/Recorder/Head-Tracking stream, manages `tryShowColorOsNativePopup`, `closeColorOsNativePopup`, and `triggerColorOsConnectedCapsule`. |
| `coloros/ColorOsHooks.kt` | Entry point for all ColorOS processes (`ColorOsHost`) + `ColorOsLauncherHide` (`com.android.launcher` and `system_server`). Manages `RemotePreferences` listener, `CachedBluetoothDevice`/`BluetoothDevice.getBatteryLevel()`, `AirpodsDiscoveryActivity` launches with `lp_origin=true` + dedup, `wakeMyDevices()`, and `com.oplus.melody`/`com.heytap.accessory` hooks. |
| `coloros/ColorOsBluetooth.kt` | Hooks in `com.android.bluetooth`: enables `OplusBtFeatureConfigHelper.hasAirpodsFeature() = true` (native L/R/Case battery), injects battery/ANC/CA/ear-detection into `AirPodsManager` & `OplusRemoteDevicesExtImpl`, and blocks competing native `AirPodsManager.connectToAirPodsSocket` connections so LibrePods retains the exclusive L2CAP link. |
| `coloros/ColorOsPanel.kt` | Hooks in `com.heytap.mydevices` and `com.oplus.wirelesssettings`: enables `FeatureOption.isSupportAirPods` & `CachedBluetoothDevice.isTotallySupportAirPods`, routes Bluetooth settings clicks to the native AirPods page (or `ColorOsAirPodsSettingsActivity` fallback), wires ANC/Adaptive/Transparency & Spatial Audio, displays the rotating 3D video in the native bottom popup without 5s auto-dismiss, and suppresses duplicate `AirpodsDiscoveryActivity` instances. |
| `coloros/ColorOsNativeBluetoothPrefs.kt` | Injects all LibrePods features in native COUI preference styling directly into `AirpodsSettingActivity` (Adaptive Strength slider, Hearing Protection, Hearing Aid, Recorder, Heart Rate, Press & Hold, Call Controls, Camera Control, Equalizer, Connection & Microphone, Sleep, Head Gestures, Accessibility, Customize Transparency, Find My, About/Version). Manages L2CAP graying-out (`l2capKeys`), key-gated Charging Case Sounds visibility, and 2-way live sync. |
| `coloros/ColorOsNativeSubpages.kt` | Renders all subpages in-place inside `AirpodsSettingActivity` (with scroll-position preservation and Predictive Back): interactive 3-band EQ curve, Head Tracking with 3D head stream + gesture tester, Heart Rate live chart + ColorOS Workout screen, Recorder list + native long-press menu, Customize Transparency & Hearing Aid sliders (including Balance), Press & Hold with `>= 2` cycle validation, Tone Volume & Adaptive sliders, and Find My with interactive OSM map, Case/L/R cards, and Sync Now. |
| `coloros/ColorOsPoster.kt` | Replaces the default AirPods 4 artwork in `AirpodsSettingActivity` with `img_airpods_pro_3_detail.png` for AirPods Pro 3. |
| `coloros/ColorOsCapsule.kt` | Controls ColorOS Fluid Cloud / Connected Live Alert (`AirpodsManager.capsuleHelper.f` on CN build and `SeedlingCardHelper` on Global build). Triggers strictly on fresh `capsuleTriggerTime` and blocks unsolicited ColorOS-originated AirPods capsules. |
| `coloros/ColorOsSystemUi.kt` | Hooks in `com.android.systemui`: expanded Volume Panel `NoiseReductionDetailTile` with native ColorOS 17 mode icons and `cycleMask`-aware cycling; QS Bluetooth tile & AOD battery display. |
| `findhub/FindHubHooks.kt` & `FindHubBridge.kt` | Xposed integration for **Google Find Hub (`com.google.android.apps.adm`)**: injects AirPods into the device list and bridges location, Play Sound (`CaseSoundPlayer` / `BudSoundPlayer`), and live BLE RSSI Nearby Finding. |

### B. App Services, Widgets, Audio & Core

| File | Role & Key Responsibilities |
| --- | --- |
| `services/LibrePodsService.kt` | Core service managing `AppleDevice` (L2CAP/AACP + BLE), bottom popup gating (ColorOS & `ProximityCardWindow`), out-of-ear A2DP disconnect & reconnect block, Fluid Cloud triggers, and live updates for all 6 home-screen widgets (including `onConfigurationChanged` DayNight refresh). |
| `presentation/widgets/` (`CouiWidgetRenderer.kt`, `CouiBatteryWidget.kt`, `CouiNoiseControlWidget.kt`, `CouiControlCenterWidget.kt`, `CouiCompactWidget.kt`, `BatteryWidget.kt`, `NoiseControlWidget.kt`) | **6 Home-Screen Widgets**: 2 original classic widgets (`AirPods Battery`, `Noise Control`) preserved alongside 4 new **COUI 17 widgets** (`COUI AirPods Battery 4×1`, `COUI Noise Control 4×1`, `COUI AirPods Control Center 4×2`, `COUI AirPods Card 2×2`) with DayNight COUI color tokens, anti-aliased rounded-cap Canvas progress rings/bars, one-tap Connect & ANC cycling, and real-time sync. |
| `findmy/CaseSoundPlayer.kt` | Plays Charging Case sound (Owner FMNA, Non-Owner FMNA, DULT) **continuously in a loop** until manually stopped (red X). `warmUp()` immediately preempts background `OwnerKeepAlive` (`CaseGattCoordinator.preemptBackgroundNow`), and the pre-warm fast-path runs a 2s self-healing watchdog that reconnects cleanly if a cached GATT connection went stale. |
| `audio/virtualmic/VoipPlaybackRoute.kt` & `VirtualMicManager.kt` | High Quality Two-Way Audio: suppresses proximity sensor screen-off during AirPods calls (`DisplayPowerProximityStateController` + `PowerManagerService.acquireWakeLockInternal`), tracks concurrent callers (`ringings` map to prevent 2nd-call SCO fallback), and restores stereo A2DP + media playback post-call (`schedulePostCallStereoReconnect`). |
| `presentation/screens/settings/AppSettingsScreen.kt` | Hosts the **Native Integration** section (Native ColorOS Integration, Google Find Hub Integration, Hide app icon from system launcher). |
| `utils/KotlinModule.kt` | Registers `ColorOsHooks.install(...)`, `FindHubHooks.install(...)`, `VoipPlaybackRoute`, PSM 31 Bluetooth hooks, and `ColorOsLauncherHide.installInSystemServer(...)`. |
| `AndroidManifest.xml` | Declares `LauncherAlias`, `MODULE_SETTINGS`, `ColorOsAirPodsSettingsActivity`, `ColorOsFeatureActivity`, and all 6 AppWidget receivers. |
| `META-INF/xposed/scope.list` | Xposed scope covering `com.android.bluetooth`, `com.heytap.mydevices`, `com.heytap.accessory`, `com.android.systemui`, `com.android.launcher`, `com.oplus.wirelesssettings`, `com.oplus.melody`, `com.google.android.apps.adm`, and `system_server`. |

---

## 4. Key Detail Logic & Resolved Bug Scenarios

### 1. L2CAP Dependency (Graying Out When Disconnected)
- **Disabled without L2CAP (`l2capKeys` in `ColorOsNativeBluetoothPrefs.kt`):** Adaptive Strength slider, Adaptive Volume, Loud Sound Reduction, CA Pause Music, High Quality Two-Way Audio, Sleep Detection, Optimized Charging, Allow Off Mode, Press & Hold, Call Controls, Camera Control, Microphone Mode, Accessibility, Hearing Protection, Equalizer, Heart Rate, Head Gestures, Hearing Aid, Customize Transparency.
- **Always active (even without L2CAP):** Connect to this device automatically, Disconnect AirPods when not wearing, Recorder (manage saved recordings), Find My, and About / Version Info.

### 2. Find My Sync (Manual & Periodic)
- Both manual sync (`findmy_sync_now`) and the 15-minute `FindMyAutoRefresh` worker call `FindMyPython.ensureStarted(context)` before `FindMyPython.anisette()` and record outcomes via `FindMyAutoRefresh.recordRun(...)`.

### 3. Connected Live Alert (Fluid Cloud)
- Triggered exclusively by `LibrePodsService.showIsland(device, IslandType.CONNECTED)` on `EarPresence.NONE -> IN_EAR` via `capsuleTriggerTime` (handled at most once per trigger, max 15s age), with an Xposed hook guard on `AirpodsCapsuleHelper.f` blocking unsolicited ColorOS triggers.

### 4. Bottom Popup Reliability (ColorOS & Standard `ProximityCardWindow`)
- Only shown when valid bud battery levels exist and at least one bud is inside the case (`IN_CASE` or `CHARGING`/`OPTIMIZED_CHARGING`) — never when simply removing both buds from the ears.
- Manual dismissal (Done button or swipe-down gesture) suppresses reappearance until the BLE signal disappears for > 3 seconds (`bleSilentOver3s`) or in-ear is detected.
- Both ColorOS and standard `ProximityCardWindow` use the unified `newBleSession || stateTrigger` trigger.

### 5. Disconnect When Not Wearing & Out-of-Ear A2DP Block (`LibrePodsService.kt`)
- Once both buds have been worn (`EarPresence.FULL` → `armedForEarRemoval`), removing both disconnects audio and sets `outOfEarA2dpBlocked` + `reconnectBlock = Long.MAX_VALUE`, preventing automatic A2DP reconnection until at least one bud returns to `IN_EAR` or `IN_CASE`.

### 6. High Quality Two-Way Audio (`VoipPlaybackRoute.kt` & `VirtualMicManager.kt`)
- Blocks proximity sensor screen-off during AirPods VoIP calls via `DisplayPowerProximityStateController` and `PowerManagerService.acquireWakeLockInternal`.
- Prevents post-call single-earbud mono via `schedulePostCallStereoReconnect()` (`reconnectA2dp()` after 2s idle when `mode == MODE_NORMAL && !isBluetoothScoOn`) and automatically resumes paused media via `KEYCODE_MEDIA_PLAY`.

### 7. Charging Case Sounds, Low-Battery Alert & Continuous Case Locator Sound
- "Toggle Charging Case Sounds" is only shown when Find My iCloud keys have been recovered.
- Case low-battery warning triggers at **<= 20%**.
- Case locator sound (`CaseSoundPlayer.kt`) loops automatically on `Sound_Completed` until manually stopped; `warmUp()` preempts `OwnerKeepAlive` immediately and the pre-warm fast-path auto-recovers after 2s if the cached GATT link went stale.

### 8. Home-Screen Widgets & Codebase Hygiene
- All 6 widgets (2 Classic + 4 COUI 17) are updated on battery, listening mode, connection state, OwnerKeepAlive case-battery, and Light/Dark mode (`onConfigurationChanged`) changes.
- All code comments (`//`, `/* */`, `/** */`, `#`, `<!-- -->`) and internal developer logs across `:app`, `:core`, and `:findmy` are standardized to English; German user-facing localization (`values-de/strings.xml` and `loc(...)`) is preserved.

---

## 5. Build, Installation & Reload (Windows PowerShell 5.1)

Both FOSS variants (`:app:assembleFossDebug` and `:app:assembleFossRelease`) are always built together. R8 minification and resource shrinking are enabled for Release. MSYS2 (`C:\msys64\usr\bin`) must be on `PATH` for the `:findmy` Unicorn CMake build.

Output APKs:
- `android/app/build/outputs/apk/foss/debug/app-foss-debug.apk`
- `android/app/build/outputs/apk/foss/release/app-foss-release.apk`

```powershell
# 1. Configure environment & run core unit tests + both FOSS APK builds
$env:JAVA_HOME = 'E:\.android\Android Studio\jbr'
$env:ANDROID_HOME = 'E:\Android_SDK'
$env:PATH = "C:\msys64\usr\bin;$env:PATH"
cd E:\librepods_findmy_test\android
.\gradlew.bat :core:testDebugUnitTest :app:assembleFossDebug :app:assembleFossRelease --console=plain

# 2. Install Debug APK onto the connected device
E:\Android_SDK\platform-tools\adb.exe install -r -d "E:\librepods_findmy_test\android\app\build\outputs\apk\foss\debug\app-foss-debug.apk"

# 3. Reload hooks in UI processes (IMPORTANT: do NOT kill com.android.bluetooth!)
adb shell am force-stop com.heytap.mydevices
adb shell am force-stop com.oplus.wirelesssettings
# Only if ColorOsSystemUi.kt changed:
adb shell 'su -c "killall com.android.systemui"'
# Ensure LibrePodsService is running:
adb shell am startservice -n me.kavishdevar.librepods/.services.LibrePodsService

# 4. Inspect logs
adb logcat -d -s LibrePodsHook:V CaseSoundPlayer:V AndroidRuntime:E
```

---

## 6. Important Pitfalls & Rules for Future Changes

1. **NEVER blindly run `killall com.android.bluetooth`:** On ColorOS 16/17 this disrupts O+Connect (`com.oplus.linker` / `com.heytap.accessory`) and drops PC links. Changes to `ColorOsBluetooth.kt` take effect cleanly after toggling Bluetooth or rebooting.
2. **Respect `com.heytap.mydevices` process separation:**
   - The main process `com.heytap.mydevices` hosts `AirpodsManager` and launches `AirpodsDiscoveryActivity`.
   - The UI (`AirpodsSettingActivity`, `AirpodsDiscoveryActivity`, `ColorOsNativeBluetoothPrefs`, `ColorOsNativeSubpages`) runs in the separate **`com.heytap.mydevices:ui`** process.
   - Static in-memory fields in `ColorOsHost` are NOT shared between the two processes; communicate via `RemotePreferences` or Broadcasts.
3. **Overlay permission:** The fallback bottom popup (`ColorOs17BottomPopup`) requires `SYSTEM_ALERT_WINDOW` (`adb shell appops set me.kavishdevar.librepods SYSTEM_ALERT_WINDOW allow`).
4. **Do not overwrite original LibrePods UI or classic widgets:** Keep standard LibrePods screens and classic widgets (`BatteryWidget`, `NoiseControlWidget`) intact; place ColorOS/COUI variants in dedicated `ColorOs*` / `Coui*` classes.
5. **Broadcast receivers on Android 14+:** In hooked processes (`ColorOsNativeSubpages.kt`), always register receivers with `Context.RECEIVER_EXPORTED` because LibrePods broadcasts from a different UID.
6. **Keep the Git working tree clean:** Temporary debug/log files in the repo root (`otp*.txt`, `logcat_dump*.txt`, `bt_bugreport.zip`, `btsnoop_owner_latest.cfa`, `build_*.log`, `release/`, `android/hs_err_*.log`) must not be staged in commits.
7. **English code comments:** Keep all source code comments (`//`, `/* */`, `/** */`, `#`, `<!-- -->`) and internal developer logs in English; keep user-facing translations in `values-de/strings.xml` and `loc(...)`.
