# LibrePods × ColorOS 17 Integration – Technische Dokumentation & Handoff

**Stand 27.12.2026** · Diese Übergabe beschreibt die native ColorOS-17-Integration und die Compose-Fallbacks einschließlich des lokalen Arbeitsbaums. Ein Checkout von `d83f58e` enthält die neuesten Änderungen noch nicht.

### Änderungen seit dem Handoff vom 24.12.2026

| Stand | Änderungen und Einstiegspunkte |
| --- | --- |
| `a7f5e82`, `15fa8f3` | ColorOS und Find My, Steuerung der Case-Ladetöne über `CaseChargingSoundsCard` und `CaseChargingSoundsController`. Ladetöne, Suchton und Owner-Ping sind getrennte Funktionen. |
| `aad881d` | GitHub Actions lädt einzelne APKs mit `archive: false` hoch. Der Play-Build bleibt ein separates AAB. |
| `2784553` | Find-My-Nahsuche und Töne für Case und Buds, Zurücklasswarnungen mit sicheren Zonen, ColorOS-Seiten und Workout-Anzeige in der Fluid Cloud. |
| `7132dd1`, `85e013b` | UI und virtuelles Mikrofon (`VirtualMicManager`, Wiederverbindung nach ACL-Wechsel), BLE-Scan, lokale Bluetooth-Adresse und Headtracking über Shizuku (`PrivilegedShell`, `HeadTrackerUserService`). |
| `d83f58e` | Firmware-Versionsprüfung über `AirPodsFirmwareChecker`, `VersionInfoScreen` und ColorOS-Unterseiten. Erweiterungen an `LeftBehindMonitor` und Owner Keep-Alive. |
| Lokal nach `d83f58e` | Popup, Auto-Connect, bestätigter Owner-Ping, passiver Debug-Button und gekoppelter FOSS-Build. Details in Abschnitt 4 und 5. |

**Gerätestand:** Die Debug-APK `2.0.0-alpha.4-debug` mit „Case-Modus prüfen“ wurde am 27.12. per `adb install -r` auf dem CPH2841 installiert. Paketversion und Update-Zeit wurden ausgelesen. Die Release-APK wurde gebaut, aber nicht installiert. Hook-Reload und Verhalten mit echten AirPods sind noch offen.

---

## 1. Systemkontext & Zielarchitektur

- **Testgerät:** OPPO CPH2841 (gerootet, ColorOS 17), AirPods Pro 3
- **Xposed-Framework:** LSPosed / Vector (API 102, `libxposed` API)
- **My Devices (`com.heytap.mydevices`):**
  - **CN-Build (`17.25.10`):** Enthält `AirpodsSettingActivity`, `AirpodsSettingMiddleActivity`, `AirpodsDiscoveryActivity` und `AirpodsManager` -> ermöglicht **100 % native ColorOS 17 UI-Injektion** direkt in die System-AirPods-Seite.
  - **Global-Build (`17.25.30`):** Enthält die AirPods-Seiten nicht -> automatischer Fallback auf unsere **1:1 nachgebaute ColorOS 17 Jetpack-Compose-UI** (`ColorOsAirPodsSettingsActivity`, `ColorOsFeatureActivity`, `ColorOs17BottomPopup`).
- **Dual-Mode-Schalter in LibrePods (`AppSettingsScreen.kt`):**
  - **ColorOS 17 Integration (AN):** Nutzt native ColorOS-Popups, Fluid Cloud Live Alert, SystemUI Volume-Panel-Kacheln, L/R/Case-Akku in Bluetooth/QS, unterdrückt die LibrePods-Akkubenachrichtigung und das LibrePods-Island.
  - **ColorOS 17 Integration (AUS):** Stellt das normale LibrePods-Verhalten (eigene Popups, Island, Benachrichtigung) vollständig wieder her.
  - **App-Icon im Launcher ausblenden:** Versteckt LibrePods im System-Launcher (`LauncherAlias` + Hooks in `com.android.launcher` und `system_server`), während LibrePods weiterhin über den Einstellungs-Button in LSPosed/Vector (`MODULE_SETTINGS`) geöffnet werden kann.

---

## 2. Architektur & Prozessübergreifende Kommunikation (IPC)

LibrePods läuft im eigenen Prozess (`me.kavishdevar.librepods`), während die Hooks in Systemprozessen laufen (`com.android.bluetooth`, `com.heytap.mydevices`, `com.heytap.mydevices:ui`, `com.android.systemui`, `com.oplus.wirelesssettings`, `com.oplus.melody`, `com.heytap.accessory`, `com.android.launcher`, `system_server`).

```text
┌────────────────────────────────────────────────────────────────────────────┐
│ LibrePodsService (me.kavishdevar.librepods)                                │
│  • AppleDevice (L2CAP/AACP + BLE)                                          │
│  • ColorOsDeviceRegistry:                                                  │
│     - 2s Heartbeat + colorOsForceSyncFlow -> RemotePreferences(PREFS)      │
│     - BroadcastReceiver(ACTION_COLOROS_CONTROL) -> AACP / Settings / Sync  │
│     - Broadcasts zurück an com.heytap.mydevices:                           │
│         COLOROS_HEAD_POSE, COLOROS_GESTURE_RESULT,                         │
│         COLOROS_RECORDINGS_UPDATED, COLOROS_FINDMY_UPDATED                 │
└─────────────────────────┬──────────────────────────────▲───────────────────┘
                          │ LSPosed RemotePreferences    │ Broadcasts
                          │ ("librepods_coloros")        │ (ACTION_COLOROS_CONTROL)
                          ▼                              │
┌────────────────────────────────────────────────────────────────────────────┐
│ ColorOsHooks / ColorOsHost (in jedem gehookten Systemprozess)              │
│  • LIVE_STATE (JSON von ColorOsPodsState, TTL 60s)                         │
│  • POPUP_REQUEST ("open" / "close" für AirpodsDiscoveryActivity)           │
│  • KNOWN_AIRPODS / PRO_3_ADDRESSES / COLOROS_ENABLED / HIDE_LAUNCHER_ICON  │
└────────────────────────────────────────────────────────────────────────────┘
```

### Wichtige RemotePreferences-Keys (`PREFS = "librepods_coloros"`)
- `coloros_enabled` (`Boolean`): Master-Switch für die gesamte ColorOS-Integration.
- `hide_launcher_icon` (`Boolean`): Versteckt das App-Icon im ColorOS-Launcher.
- `live_state` (`String` JSON): Serialisierter `ColorOsPodsState` (Akkus, Ladezustände, ANC-Modus, In-Ear, alle AACP-Schalter, EQ-Bänder, Transparency-Slider, Heart Rate, Recordings-Liste, Find-My-Items/Auto-Sync-Status, `cycleMask`, `capsuleTriggerTime` usw.).
- `popup_request` (JSON-String) übermittelt `open` oder `close` für `AirpodsDiscoveryActivity`. `lidClosed=true` kennzeichnet ein bestätigtes Zuklappen.
- `known_airpods` / `pro_3_addresses` (`String` CSV): Bekannte AirPods-MACs bzw. AirPods-Pro-3-MACs.

### Lokale UI-Persistenz (`coloros_ui_prefs` in LibrePods)
Einige Einstellungen, die AirPods ohne aktive L2CAP-Verbindung nicht liefern oder für die ein schneller Offline-Fallback gebraucht wird, werden zusätzlich in `coloros_ui_prefs` pro MAC gespeichert:
- `smart_routing_<MAC>` (*Connect to this device automatically*)
- `cycle_mask_<MAC>` (*Noise Control Cycle*-Bitmaske)

---

## 3. Vollständige Datei-Übersicht

### A. Xposed-Hooks (`android/app/src/main/kotlin/me/kavishdevar/librepods/xposed/coloros/`)

| Datei | Rolle & wichtigste Funktionen |
|---|---|
| `ColorOsPodsState.kt` | Datenmodell (`ColorOsPodsState`) + JSON-Encoder/Decoder für alle über IPC geteilten Werte (inkl. `cycleMask`, `capsuleTriggerTime`, `findMyItemsJson`, `recordingsList`, `highQualityTwoWay`, `adaptiveStrength`, `tr*`, `eq*` etc.). |
| `ColorOsDeviceRegistry.kt` | Brücke im LibrePods-Prozess: publiziert `LIVE_STATE` (2s Heartbeat + sofortiges `colorOsForceSyncFlow`), empfängt `ACTION_COLOROS_CONTROL`-Broadcasts, steuert AACP/ATT/Settings/FindMy-Sync/Recorder/Head-Tracking-Stream, verwaltet `tryShowColorOsNativePopup` (inkl. 12s-Dedup & Akku-Check), `closeColorOsNativePopup` und `triggerColorOsConnectedCapsule`. |
| `ColorOsHooks.kt` | Einstiegspunkt für alle ColorOS-Prozesse (`ColorOsHost`) + `ColorOsLauncherHide` (Hooks für `com.android.launcher` und `system_server`). Verwaltet `RemotePreferences`-Listener, `CachedBluetoothDevice`/`BluetoothDevice.getBatteryLevel()`, `AirpodsDiscoveryActivity`-Starts mit `lp_origin=true` + Dedup, `wakeMyDevices()` und `com.oplus.melody`/`com.heytap.accessory`-Hooks. |
| `ColorOsBluetooth.kt` | Hooks in `com.android.bluetooth`: aktiviert `OplusBtFeatureConfigHelper.hasAirpodsFeature() = true` (nativ L/R/Case-Akku), injiziert Batterie/ANC/CA/Ear-Detection in `AirPodsManager` & `OplusRemoteDevicesExtImpl`, und blockiert konkurrierende native `AirPodsManager.connectToAirPodsSocket`-Verbindungen, damit LibrePods die exklusive L2CAP-Verbindung behält. |
| `ColorOsPanel.kt` | Hooks in `com.heytap.mydevices` und `com.oplus.wirelesssettings`: aktiviert `FeatureOption.isSupportAirPods` (`com.oplus.wirelesssettings.k.D()`) & `CachedBluetoothDevice.isTotallySupportAirPods`, leitet Klicks in Bluetooth-Einstellungen direkt auf die native AirPods-Seite (oder Fallback `ColorOsAirPodsSettingsActivity`), verdrahtet ANC/Adaptive/Transparency & Spatial Audio in `AirpodsSettingActivity`, zeigt das rotierende 3D-Video im nativen Bottom-Popup ohne 5s-Auto-Dismiss, und unterdrückt doppelte/ungefragte `AirpodsDiscoveryActivity`-Instanzen in `onCreate`. |
| `ColorOsNativeBluetoothPrefs.kt` | Injiziert sämtliche LibrePods-Funktionen in nativer COUI-Preference-Optik direkt in `AirpodsSettingActivity` (in exakt der LibrePods-Reihenfolge): Adaptive-Strength-Slider (erscheint nur im Adaptive-Modus), Hearing Protection, Hearing Aid, Recorder, Heart Rate, Press & Hold, Call Controls, Equalizer, Connection & Microphone, Sleep, Head Gestures, Accessibility (inkl. nativem Tone-Volume-Slider), Customize Transparency, Find My, About/Version. Steuert L2CAP-Ausgrauung (`l2capKeys`) und 2-Wege-Live-Sync. |
| `ColorOsNativeSubpages.kt` | Rendert alle Unterseiten **in-place** direkt im COUI-Preference-Screen von `AirpodsSettingActivity` (mit Scroll-Position-Preservation und Predictive Back): interaktive 3-Band-EQ-Kurve, Head-Tracking mit 3D-Kopf-Stream + Gesten-Tester + Flip Pitch/Roll + Auto-Recenter, Heart-Rate-Live-Chart (10er-Y-Achse) + nativer ColorOS-Workout-Screen, Recorder mit Aufnahme-Liste + nativem ColorOS-Long-Press-Menü (Abspielen/Umbenennen/Teilen/Löschen), Customize Transparency Slider, Press & Hold mit Cycle-Validierung (`>= 2` Modi), native Tone-Volume- & Adaptive-Slider mit Ticks & Contour-Glow, sowie native Find-My-Unterseite mit interaktiver 2-Finger-Zoom-OSM-Karte (dunkel/hell), Case/L/R-Karten mit Pro-3-Icons, Sync-Now-Button und 15-Min-Auto-Sync. |
| `ColorOsPoster.kt` | Ersetzt das AirPods-4-Standardbild in `AirpodsSettingActivity` durch `img_airpods_pro_3_detail.png` für AirPods Pro 3. Liest MAC aus allen möglichen Intent-Extras (`address`, `device_mac`, `bluetooth_device`, `BluetoothDevice`-Objekte, Activity-Felder + aktiver State) und erzwingt das Poster in `showAirpodsPosterFromDeviceModel`, `onCreate` und `onResume` (inkl. verzögertem Nachziehen) – funktioniert auch beim Öffnen über den *Settings*-Button im Bottom-Popup. |
| `ColorOsCapsule.kt` | Steuert ColorOS Fluid Cloud / Connected Live Alert (sowohl `AirpodsManager.capsuleHelper.f` im CN-Build als auch `SeedlingCardHelper` im Global-Build). Löst ausschließlich bei frischem `capsuleTriggerTime` (aus `LibrePodsService.showIsland(..., IslandType.CONNECTED)`) aus und installiert einen Hook-Guard auf `AirpodsCapsuleHelper.f`, der ungefragte ColorOS-eigene Auslösungen für AirPods blockiert. |
| `ColorOsSystemUi.kt` | Hooks in `com.android.systemui`: (1) Erweitertes Lautstärke-Panel: `NoiseReductionDetailTile` zeigt den aktuellen Modus-Text (*Noise Canceling / Adaptive / Transparency / Off*), setzt die **nativen ColorOS-17-Modus-Icons** (`qs_detail_tile_noise_reduction_open`, `_adaptive`, `_transparent`) via `QSTileImpl$ResourceIcon` und schaltet beim Tippen **nur durch die in `cycleMask` ausgewählten Modi**. (2) `SpatialAudioDetailTile` umfunktioniert zu *Conversation awareness* (Ein/Aus). (3) Akkustand für Bluetooth-Widgets. |
| `CompactPodsLayout.kt` | Hilfs-Layout-Observer für kompakte Kapsel-Darstellung in SystemUI. |
| `ColorOsMock.kt` | Optionaler Mock-Helper (der Mock-Tester-Eintrag wurde aus der Settings-UI auf Nutzerwunsch entfernt). |

### B. 1:1 ColorOS 17 Fallback-UI (`android/app/src/main/kotlin/me/kavishdevar/librepods/presentation/`)

| Datei | Rolle & wichtigste Funktionen |
|---|---|
| `activities/ColorOsContourGlow.kt` | Eigene ColorOS-17-Designsprache in Jetpack Compose: AGSL-GPU-Shader für den echten Contour-Glow-Rahmen, Bounce- & Richtungs-Stretch-Physik (inkl. Weiterziehen außerhalb der Button-Fläche), ColorOS-17-Switches, Pill-Slider mit Ticks & Glow, Glass-Back-Button und ColorOS-Floating-Popup-Menü (mit Bounce + Contour Glow). |
| `activities/ColorOsAirPodsSettingsActivity.kt` | 1:1-Nachbau der ColorOS 17 AirPods-Hauptseite (Fallback für Global `MyDevices`): AirPods Pro 3 Case+Buds-Darstellung, zentrierte L/R/C-Akku-Anzeige, Noise-Control-Buttons (ANC/Adaptive/Transparency inkl. dynamischem Adaptive-Slider), Connect-Button bei Trennung, Spatial Audio, alle LibrePods-Toggles in identischer Reihenfolge und L2CAP-Ausgrauung. |
| `activities/ColorOsAirPodsSubpages.kt` | Fallback-Unterseiten im ColorOS-17-Stil (Press & Hold, Call Controls, Microphone Mode, Accessibility inkl. Tone-Volume-Slider 25–125 %, Hearing Protection, Version Info). |
| `activities/ColorOsFeatureActivity.kt` | Host-Activity für komplexe Fallback-Feature-Screens (`equalizer`, `heart_rate`, `head_tracking`, `recordings`, `hearing_aid`, `transparency`, `find_my`). |
| `activities/ColorOsFeatureScreens.kt` | ColorOS-17-Implementierungen der Feature-Screens: interaktives 3-Band-EQ (Touch-Kurve), Head-Gestures mit 3D-Kopf + Tester + Flip Pitch/Roll + Auto-Recenter, Heart Rate + ColorOS Workout, Recorder mit ColorOS-Long-Press-Kontextmenü (Umbenennen/Teilen/Löschen), Customize Transparency Slider. |
| `components/apple/ColorOsFindMyScreen.kt` | Dedizierter ColorOS-17-Find-My-Screen (nur für `ColorOsFeatureActivity`): OSM-Karte (Tap zum Expandieren, ColorOS-Pin-Marker), Case/L/R-Karten mit Pro-3-Bildern, Sync-Now-Button, 15-Min-Auto-Sync-Toggle, Debug-Tools nur im LibrePods-Debug-Mode. |
| `components/apple/FindMyGateway.kt` & `FindMyMapScreen.kt` | **Wiederhergestellt auf das originale LibrePods-UI**, damit innerhalb der LibrePods-App selbst weiterhin der normale LibrePods-Find-My-Screen öffnet – ergänzt um den Fix `FindMyPython.ensureStarted(context)` + `FindMyAutoRefresh.recordRun(...)` im „Jetzt aktualisieren“-Button. |
| `overlays/ColorOs17BottomPopup.kt` & `ProximityCardWindow.kt` | 1:1 ColorOS-17-Bottom-Popup als Fallback (mit drehenden AirPods + Case, zentrierten Akkuständen, Settings/Connect/Done-Buttons mit Bounce + Contour Glow). |

### C. Core-, Service-, Manifest- & Konfigurationsänderungen

| Datei | Änderung |
|---|---|
| `services/LibrePodsService.kt` | Unterdrückt die permanente LibrePods-Akkubenachrichtigung, wenn `ColorOsIntegrationPrefs.isEnabled` aktiv ist; ruft bei `showIsland(..., IslandType.CONNECTED)` `triggerColorOsConnectedCapsule(this, device)` auf; nutzt `tryShowColorOsNativePopup` / `closeColorOsNativePopup` bei Lid-Open, Lid-Close und In-Ear. |
| `core/devices/AppleDevice.kt` | `toggleListeningMode(modeBit)` fällt bei fehlendem/0 `LISTENING_MODE_CONFIGS` auf `0x0E` statt `0` zurück (verhindert ungültige Einzelbit-Masken). |
| `repository/RecordingRepository.kt` | Behebt `IllegalArgumentException: Invalid UUID string` bei manuell umbenannten `.wav`-Dateien (z. B. `jew.wav`) per deterministischem MD5-Fallback-UUID. |
| `presentation/screens/settings/AppSettingsScreen.kt` | Fügt die Schalter **ColorOS 17 Integration** und **App-Icon im System-Launcher ausblenden** hinzu (Mock-Tester entfernt). |
| `utils/KotlinModule.kt` | Registriert `ColorOsHooks.install(...)` für alle Zielpakete sowie `ColorOsLauncherHide.installInSystemServer(...)` im `system_server`. |
| `AndroidManifest.xml` | `LauncherAlias` (`activity-alias`) zum Umschalten der Launcher-Sichtbarkeit + `de.robv.android.xposed.category.MODULE_SETTINGS` auf `MainActivity` (damit LibrePods aus LSPosed/Vector heraus startbar bleibt) + Deklaration von `ColorOsAirPodsSettingsActivity` und `ColorOsFeatureActivity`. |
| `META-INF/xposed/scope.list` | Erweiterter Xposed-Scope um `com.android.bluetooth`, `com.heytap.mydevices`, `com.heytap.accessory`, `com.android.systemui`, `com.android.launcher`, `com.oplus.wirelesssettings`, `com.oplus.melody`. |
| `res/drawable-nodpi/img_airpods_pro_3_detail.png` | Hochauflösendes AirPods-Pro-3-Detailbild (Case + Buds) für `ColorOsPoster` und die Fallback-UI. |
| `res/values/strings.xml` & `values-de/strings.xml` | Deutsche und englische Strings für Integration-Toggle, Launcher-Hide und UI-Labels. |

---

## 4. Wichtige Detail-Logiken & gelöste Bug-Szenarien

### 1. L2CAP-Abhängigkeit (Ausgrauung bei fehlender L2CAP-Verbindung)
- **Ausgegraut ohne L2CAP (`l2capKeys` in `ColorOsNativeBluetoothPrefs.kt`):**
  - Adaptive-Strength-Slider, Adaptive Volume, Loud Sound Reduction, CA Pause Music, **High quality two way audio (`lp_pref_hq_two_way`)**, Pause media when falling asleep, Optimized Charging, Allow Off Mode, Press & Hold, Call Controls, Microphone Mode, Accessibility, Hearing Protection, Equalizer, Heart Rate, Head Gestures, Hearing Aid, Customize Transparency.
- **Immer aktiv (auch ohne L2CAP):**
  - **Connect to this device automatically (`lp_pref_smart_routing`)** – wird lokal in `coloros_ui_prefs` persistiert und bei bestehender Verbindung per AACP gesendet.
  - **Disconnect AirPods when not wearing (`lp_pref_disconnect_not_wearing`)**.
  - **Recorder (`lp_feat_rec`)** – gespeicherte Aufnahmen können jederzeit geöffnet, abgespielt, umbenannt, geteilt und gelöscht werden.
  - **Find My** und **About / Version Info**.

### 2. Find My Synchronisierung (manuell & automatisch)
- Sowohl der manuelle Sync (`findmy_sync_now` in `ColorOsDeviceRegistry.kt`, `FindMyMapScreen.kt`, `ColorOsFindMyScreen.kt`) als auch der 15-Min-Worker (`FindMyAutoRefresh`) rufen vor `FindMyPython.anisette()` zwingend `FindMyPython.ensureStarted(context)` auf und protokollieren das Ergebnis über `FindMyAutoRefresh.recordRun(...)`.
- In `ColorOsNativeSubpages.kt` registriert die `"find_my"`-Unterseite `registerLiveSubpageReceiver(ctx)` für `COLOROS_FINDMY_UPDATED` **und** besitzt einen Live-State-Fallback in `updateFindMyLiveUi(...)`, sodass der *Synchronize location now*-Eintrag nie auf *„Synchronizing…“* hängen bleibt.

### 3. Connected Live Alert (Fluid Cloud) – kein zufälliges Auslösen mehr
- Früher riet `ColorOsCapsule` über `!wasInEar` im 2s-Polling, ob die Buds neu eingesetzt wurden -> jedes `MyDevices`-Restart oder kurze Paket-Flackern löste erneut das Connected-Popup aus.
- Jetzt setzt ausschließlich `LibrePodsService.showIsland(device, IslandType.CONNECTED)` (welches nur beim Übergang `EarPresence.NONE -> IN_EAR` feuert) `capsuleTriggerTime`.
- `ColorOsCapsule` verarbeitet jeden `capsuleTriggerTime` höchstens einmal (`lastHandledTriggerTime`, max. 15s alt) und blockiert per Xposed-Hook auf `AirpodsCapsuleHelper.f` zusätzlich ungefragte ColorOS-eigene Auslösungen für bekannte AirPods.

### 4. Doppeltes Bottom-Popup (`AirpodsDiscoveryActivity`) verhindert
- Drei Schichten gegen doppelte Popups (LibrePods BLE+AACP-Doppeltrigger und parallele ColorOS-eigene Discovery-Starts):
  1. `ColorOsDeviceRegistry.tryShowColorOsNativePopup`: 12s-Cooldown pro MAC + Akku-Validierung (kein Popup ohne mindestens einen gültigen Akkustand `1..100`).
  2. `ColorOsHooks.showNativePopup`: `lp_origin=true`-Marker, `FLAG_ACTIVITY_SINGLE_TOP`, 12s-Launch-Cooldown, `fromStart`-Altersgrenze (2,5s).
  3. `ColorOsPanel` (`AirpodsDiscoveryActivity.onCreate` im `:ui`-Prozess): schließt sofort ungefragte Nicht-LibrePods-Popups (wenn `host.active() != null`) sowie Duplikate innerhalb von 8s oder bei bereits offener Activity.
- Erst nach 500 ms mit weiterhin geschlossenem Deckel meldet der Dienst `lidClosed=true`. Registry und Hooks setzen dann die Zeitstempel für die erneute Anzeige zurück. Beim Schließen wegen In-Ear bleibt der Duplikatschutz bestehen.
- Bei fehlenden Akkudaten wartet der Dienst bis zu 250 ms ab dem Popup-Auslöser. Danach kann das lokale Overlay auch ohne Akkuwerte starten und diese nachtragen. Die native Anzeige benötigt weiterhin gültige Werte. Die 250 ms enthalten weder die BLE-Suchzeit noch die Startzeit der Activity.

### 5. Press & Hold Noise Control Cycle + Volume-Panel-Kopplung
- `ColorOsDeviceRegistry` verarbeitet `cycle_anc` (`0x02`), `cycle_adp` (`0x08`), `cycle_trp` (`0x04`), `cycle_off` (`0x01`) explizit nach Zielwert (`0`/`1`), erzwingt mindestens 2 aktive Modi, speichert die Maske in `coloros_ui_prefs` (`cycle_mask_<MAC>`), sendet `LISTENING_MODE_CONFIGS` an die AirPods und triggert sofort `colorOsForceSyncFlow`.
- `ColorOsSystemUi.NoiseReductionDetailTile` liest `podState.cycleMask` und schaltet beim Tippen exakt durch die dort aktivierten Modi, mit den passenden nativen ColorOS-17-Icons (`qs_detail_tile_noise_reduction_open`, `_adaptive`, `_transparent`).

### 6. BLE, Deckel und automatische Verbindung

- `BLEManager.kt` verwendet für Sichtungen und Zeitlimits dieselbe monotone Uhr. Nach Scanfehlern ist ein Neustart unter Beachtung des Scanlimits vorgesehen. Bei laufendem Scan verfällt ein offener Deckel ohne weitere Signale nach 2,5 s, bei Low Power oder verbundenen Buds im Case nach 6 s. Das sind Schwellenwerte, keine garantierten Reaktionszeiten.
- `LibrePodsService.observeAppleState` berücksichtigt einen beim Start schon offenen Deckel. `AppleDevice.loadInitialState` führt gespeicherte Daten mit dem Live-Zustand zusammen. Beim ACL-Verbindungsaufbau wird der Cache nicht erneut über aktuelle Deckel- und Akkudaten geschrieben.
- `observeAutoConnect` beobachtet Verfügbarkeit, Benutzereinstellung und Sperrzeiten. Bleibt das Gerät verfügbar, kann die App nach Ablauf der Sperre ohne erneuten Zustandswechsel verbinden. Nach manueller Trennung gelten 5 s, nach automatischer Audiotrennung wegen Ablegens 120 s. `AppleDevice.connectIfAvailable` reserviert den Versuch atomar. Eine AACP-Verbindung allein belegt noch keine aktive Audioausgabe.

### 7. Owner Keep-Alive und passive Modusprüfung

- `OwnerKeepAliveManager` plant über `OwnerKeepAliveAlarmReceiver` regelmäßige Pings und reagiert auf Verbindungswechsel sowie Separated-Sichtungen. `CaseGattCoordinator` priorisiert Nutzeraktionen vor Hintergrundzugriffen. Voraussetzung für den automatischen Ping ist „Act as an Apple device“. Außerhalb des App-Debug-Modus gilt das Standardintervall von 10 Minuten. ColorOS kann die Ausführung verschieben.
- Nach einer erfolgreichen GATT-Übertragung prüft der Manager bis zu 20 s lang frische Find-My-Signale des Cases. Ein Akkupaket allein bestätigt **kein** Nearby. Ein weiterhin gemeldetes Separated gilt als Fehlschlag. Fehlt das Modussignal, lautet der Status „Ping gesendet. Case-Modus unbekannt“. Der Zeitstempel mit fehlendem `lastPingSuccess` kennzeichnet diesen Zwischenstand. Für automatische Fehlversuche ist ein früher Folgeversuch nach nominell 120 s vorgesehen, sofern kein früherer Termin besteht. Manuelle Pings lösen diesen Retry nicht aus.
- **„Case-Modus prüfen“** erscheint bei aktivem App-Debug-Modus in den AirPods-Einstellungen für Modelle mit Case und auf der Find-My-Karte. Das gilt auch in der Release-APK. Der Button benötigt keinen aktiven Vendor-Hook. `DebugCaseModeButton` in `OwnerKeepAliveCard.kt` ruft `checkCaseMode()` auf. Dieser Scan sendet keinen Ping und löst selbst keine reaktive Verbindung aus. Unabhängige Hintergrundaufgaben bleiben aktiv.
- Bluetooth und die Scan-/Verbindungsberechtigungen müssen verfügbar sein. Die Find-My-Tabelle muss genau ein Case enthalten. Gewertet werden neue, zugeordnete Apple-Signale vom Typ `0x12` (2 Byte = Near Owner/Nearby, 25 Byte = Separated) sowie DULT-Service-Daten (`0xFCB2`, zweites Byte 0 oder 1) eines zugeordneten Cases. Ein gültiges Case-Akkusignal zählt als Sichtung ohne Modusbestätigung. Der eigenständige Debug-Scan wartet 20 s und zeigt den letzten empfangenen Modus. „Unbekannt“ bedeutet, dass in diesem Fenster kein passendes Signal eintraf. Fehler und fehlende Voraussetzungen stehen separat im Live-Log. Die Uhrzeit bezeichnet das Ende der Abfrage.
- **Änderung nach dem oben dokumentierten Geräte-Update:** Ein Owner-Ping unterbricht den Debug-Scan. Die Abfrage wartet auf den Ping und kann dessen frisches Signal aus der Nachprüfung übernehmen. Ohne solches Signal kann sie erneut scannen. Die Nachprüfung des Owner-Pings endet bei bestätigtem Nearby und verfügbarem Akku oder nach 20 s. Das Live-Log zeigt bis zu zwölf Ereignisse der aktuellen Abfrage, einschließlich Wartephasen, Scanfortschritt und Modusänderungen.

### 8. Offene Geräteprüfungen

1. Deckel beim Dienststart bereits offen lassen, anschließend schließen und rasch wieder öffnen. Native Anzeige und Fallback getrennt prüfen. Bei einem Aussetzer zuerst BLE-Sichtung, dann Deckelzustand, Verbindung und Popup-Anforderung vergleichen.
2. Nach Trennung in Reichweite bleiben. Prüfen, ob die App nach der Sperrzeit selbstständig verbindet und ob die Audioausgabe funktioniert.
3. Bei ausgeschaltetem Display einen automatischen Ping abwarten. Im Log unter `OwnerKeepAlive` zwischen bestätigtem Nearby, Separated und fehlendem Signal unterscheiden. Anschließend den zeitgestempelten Debug-Befund vergleichen. Bei deaktiviertem Debug-Modus muss der Button in beiden Varianten verschwinden.

---

## 5. Build, Installation & Reload (Windows PowerShell 5.1)

`android/app/build.gradle.kts` koppelt `assembleFossDebug` an `assembleFossRelease`. Gemeinsame Funktionen gehören in `src/main`. Der App-Schalter `LocalDebugMode` steuert die Diagnosefunktionen unabhängig vom APK-Typ. R8 und Ressourcenoptimierung sind im Release aktiv. Debug-Erfolg allein belegt keine Laufzeitgleichheit.

Die APKs liegen unter `android/app/build/outputs/apk/foss/debug/app-foss-debug.apk` und `android/app/build/outputs/apk/foss/release/app-foss-release.apk`. Ohne vollständige Release-Signierdaten verwendet die aktuelle Konfiguration den Debug-Schlüssel. Für ein Update muss die Signatur zur installierten App passen.

```powershell
# 1. Beide FOSS-APKs bauen
cd E:\librepods_findmy_test\android
.\gradlew.bat :app:assembleFossDebug

# 2. Debug als Update installieren. Seriennummer aus der Liste lokal einsetzen.
adb devices -l
$serial = "<Seriennummer>"
adb -s $serial install -r "E:\librepods_findmy_test\android\app\build\outputs\apk\foss\debug\app-foss-debug.apk"

# 3. Hooks in UI-Prozessen neu laden (WICHTIG: com.android.bluetooth NICHT killen!)
adb -s $serial shell am force-stop com.heytap.mydevices
adb -s $serial shell am force-stop com.oplus.wirelesssettings
# Nur falls ColorOsSystemUi.kt geändert wurde:
adb -s $serial shell 'su -c "killall com.android.systemui"'
# LibrePodsService sicherstellen:
adb -s $serial shell am startservice -n me.kavishdevar.librepods/.services.LibrePodsService

# 4. Logs prüfen
adb -s $serial logcat -d -s LibrePodsHook:V AndroidRuntime:E
```

---

## 6. Wichtige Fallstricke & Regeln für zukünftige Änderungen

1. **NIEMALS `killall com.android.bluetooth` einfach so ausführen:** Das stört auf ColorOS 17 O+Connect (`com.oplus.linker` / `com.heytap.accessory`) und trennt die PC-Verbindung. Änderungen an `ColorOsBluetooth.kt` greifen sauber nach einem regulären Bluetooth-Aus/Ein oder Reboot.
2. **Prozess-Trennung bei `com.heytap.mydevices` beachten:**
   - Der Hauptprozess `com.heytap.mydevices` hostet `AirpodsManager` und startet `AirpodsDiscoveryActivity`.
   - Die UI (`AirpodsSettingActivity`, `AirpodsDiscoveryActivity`, `ColorOsNativeBluetoothPrefs`, `ColorOsNativeSubpages`) läuft im separaten Prozess **`com.heytap.mydevices:ui`**!
   - Statische/In-Memory-Felder in `ColorOsHost` werden NICHT zwischen `com.heytap.mydevices` und `com.heytap.mydevices:ui` geteilt; Kommunikation zwischen beiden läuft über `RemotePreferences` oder Broadcasts.
3. **Overlay-Berechtigung:** Für das Fallback-Bottom-Popup (`ColorOs17BottomPopup`) muss `SYSTEM_ALERT_WINDOW` erlaubt sein (`adb shell appops set me.kavishdevar.librepods SYSTEM_ALERT_WINDOW allow`).
4. **Original-LibrePods-UI nicht überschreiben:** Screens innerhalb der LibrePods-App (z. B. `FindMyGateway.kt` / `FindMyMapScreen.kt`) sollen das normale LibrePods-Design behalten. ColorOS-17-spezifische Nachbauten gehören in dedizierte `ColorOs*`-Dateien (`ColorOsFindMyScreen.kt`, `ColorOsFeatureScreens.kt`, `ColorOsAirPodsSettingsActivity.kt`).
5. **Broadcast-Empfänger in Android 14+:** In gehookten Prozessen (`ColorOsNativeSubpages.kt`) Receiver immer mit `Context.RECEIVER_EXPORTED` registrieren, da LibrePods aus einem anderen UID-Prozess sendet.
6. **Sauberes Git-Arbeitsverzeichnis:** Im Root liegen noch temporäre Debug-/Log-Dateien (`otp*.txt`, `logcat_dump*.txt`, `bt_bugreport.zip`, `btsnoop_owner_latest.cfa`, `build_*.log`) – vor einem Commit nicht versehentlich mit-stagen.
