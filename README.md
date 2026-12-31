> [!WARNING]
> librepods.org is not an official website of the LibrePods project. It inaccurately claims to be the official website of the project by claiming copyrights and using the LibrePods logo in the footer. And at the same time, they say that the project is not affiliated with the LibrePods project or its developers.
>
> Please report any other such websites to [me@kavish.xyz](mailto:me@kavish.xyz)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="./imgs/banner-dark.png" />
  <source media="(prefers-color-scheme: light)" srcset="./imgs/banner.png" />
  <img alt="LibrePods" src="./imgs/banner.png" />
</picture>

<div align="center" style="margin: 20px 0px;">
<a href="https://github.com/hanslauch325-eng/librepods-find-my/actions/workflows/ci-android.yml">
  <img src="https://github.com/hanslauch325-eng/librepods-find-my/actions/workflows/ci-android.yml/badge.svg" />
</a>
<a href="https://github.com/hanslauch325-eng/librepods-find-my/issues">
  <img src="https://img.shields.io/github/issues/hanslauch325-eng/librepods-find-my" />
</a>
<a href="https://github.com/kavishdevar/librepods">
  <img src="https://img.shields.io/badge/Upstream-kavishdevar%2Flibrepods-blue" />
</a>
<a href="https://discord.gg/HhG4ycVum4">
  <img src="https://img.shields.io/discord/1441416992027574375?logoColor=white&color=5865F2&label=Discord" />
</a>
</div>

# What is LibrePods?

LibrePods allows you to use AirPods features that are exclusive to Apple devices. It implements Apple's proprietary protocols (AACP, ATT, BLE proximity/case advertisements, and Find My / FMNA) to enable noise control modes, fast ear detection, accurate battery status, head gestures, conversational awareness, Find My tracking, Google Find Hub integration, high quality two-way VoIP audio, head-tracked spatial audio, heart rate monitoring, and native ColorOS integration on Android.

> [!NOTE]
> This fork (`hanslauch325-eng/librepods-find-my`) builds on top of the Android rewrite of [kavishdevar/librepods](https://github.com/kavishdevar/librepods) and adds full **Find My**, **Google Find Hub** integration, **Native ColorOS (15/16/17)** integration, **High Quality Two-Way Audio**, **Head-Tracked Spatial Audio**, **Heart Rate & Workouts**, **Camera Control**, and more.

# Feature availability

| Feature                                                     | Linux | Android (this fork) |
| ----------------------------------------------------------- | ----- | ------------------- |
| Changing Listening Mode (Off / Transparency / ANC / Adaptive) | ✅   | ✅                  |
| Ear detection & smart out-of-ear audio disconnect           | ✅     | ✅                  |
| Battery status (Buds + Case, incl. BLE Case battery fallback & low-battery alert at ≤ 20%) | ✅ | ✅ |
| Renaming AirPods <details><summary>Note for Android</summary>On Android, you may need to re-pair your AirPods after renaming them because Android caches the previous name.</details> | ✅ | ✅ |
| Loud Sound Reduction                                        | 🔴     | ⚪                  |
| Live Head Gestures (3D head pose, nod/shake call controls)  | ⛔     | ✅                  |
| Conversational Awareness (incl. optional pause-media)       | ✅     | ✅                  |
| Automatically connect to AirPods                            | ✅     | ✅                  |
| Hearing Aid & Audiogram adjustments                         | 🔴     | ⚪                  |
| Transparency Mode customization (Amp, Balance, Tone, ANR, Conversation Boost) | 🔴 | ⚪ |
| Multi-device connectivity (Bluetooth Multipoint; 2 devices) | ⚪     | ⚪                  |
| Camera Control (stem press / long press shutter on any device) | 🔴 | ✅                  |
| [Find My (Map, Find Nearby, Instant Case & Bud Sound, Notify When Left Behind, Owner Keep-Alive, Charging Case Sounds)](#find-my) | 🔴 | ✅ / ⚪ |
| [Google Find Hub Integration](#google-find-hub-integration) | ⛔     | ⚪                  |
| [Native ColorOS Integration (15/16/17)](#native-coloros-integration) | ⛔ | ⚪             |
| [Head-tracked Spatial Audio](#spatial-audio)                | ❓     | ✅ (Shizuku / Root) |
| [Heart Rate Monitoring & Workouts](#heart-rate-monitoring)  | ⛔     | ✅                  |
| [High quality two-way audio (VoIP over A2DP + AACP mic)](#high-quality-two-way-audio) | 🔴 | ⚪ |
| Firmware version & update check (UARP / Apple Mesu)         | 🔴     | ✅                  |
| <details><summary>Other accessibility configs (click to expand)</summary><ul><li>Press speed</li><li>Press and Hold duration</li><li>Noise Cancellation with single AirPod</li><li>Volume control on swipe</li><li>Volume swipe speed</li><li>Tone / chime volume</li></ul></details> | 🔴 | ✅ |
| <details><summary>Other general configs (click to expand)</summary><ul><li>Press and Hold to cycle between listening modes / invoke digital assistant</li><li>Configure call controls & camera controls</li><li>Personalized / Adaptive Volume</li><li>Loud Sound Reduction (needs <a href="#vendorid-spoofing">VendorID spoofing</a>)</li><li>Microphone side</li><li>Pause media when falling asleep (needs recent firmware)</li><li>Enable <code>Off listening mode</code> to switch to <code>Off</code></li><li>Optimized Battery Charging</li><li>Disconnect AirPods when not wearing (disconnects audio when both buds are removed after both were worn, and keeps A2DP blocked while out-of-ear until put back in ear or into the case)</li></ul></details> | 🔴 | ✅ |

| Symbol | Meaning                                                                 |
| ------ | ----------------------------------------------------------------------- |
| ✅     | Implemented and works well                                              |
| ⚪     | Requires Xposed / LSPosed (and/or [VendorID spoofing](#vendorid-spoofing)); use at your own risk |
| 🔴     | Not implemented yet                                                     |
| ⛔     | Will not be implemented                                                 |
| ❓     | Unknown                                                                 |

## Find My

Full Apple Find My support is implemented on Android:

- **iCloud Key Recovery (`:findmy` module):** Sign in with your Apple Account, 2FA (trusted device or SMS), and iCloud Escrow device passcode. Uses an embedded **Chaquopy** Python bridge (`FindMy.py`, `NSKeyedUnArchiver`) and local **MacADI / Unicorn** Anisette generation running in an isolated `:macadi` process.
- **OpenStreetMap Location Tracking:** View your AirPods and Charging Case on an interactive **OpenStreetMap** (`osmdroid`) map with reverse-geocoded addresses, last-seen timestamps, live battery badges, and optional periodic WorkManager background refresh.
- **Find Nearby (BLE Precision Finder):** Live RSSI proximity radar for Left Bud, Right Bud, and Charging Case using rotating Find My beacon matching and encrypted Case advertisements.
- **Instant Case Sound & Bud Sound:** Play or stop sound directly on the Charging Case (with pre-warmed encrypted Owner GATT and keep-alive for near-instant playback) or on individual AirPods.
- **Notify When Left Behind:** Background separation monitor with configurable alert distance, GPS & Wi-Fi Safe Zones, and notification actions (*Show on Map* / *Ignore Location*).
- **Owner Keep-Alive & Exact BLE Case Battery:** Periodic and reactive Owner Keep-Alive sessions keep the Charging Case responsive and surface exact Case battery percentages even when the lid is closed.
- **Toggle Charging Case Sounds:** Enable or mute Charging Case charging/low-battery chimes over encrypted Owner GATT (shown automatically once Find My keys have been recovered from iCloud).

> [!IMPORTANT]
> **Why initial Find My enrollment requires an Apple device once:**
> Your AirPods must already be paired once with an Apple device (iPhone, iPad, or Mac) signed into your Apple Account so Find My keys exist in iCloud Escrow. Direct initial enrollment from Android is not possible because the AirPods' FMNA enrollment handshake (`0xFD44`) returns a device-specific **BAA attestation** (~1762 B) and requires an **Apple-signed Phase-4b pairing block** bound to that exact attestation, which can only be produced by Apple's proprietary iOS/macOS enrollment backend.
>
> Features that talk directly to the Charging Case over encrypted Owner GATT (**Case Sound**, **Owner Keep-Alive**, **Charging Case Sounds**) require Xposed/LSPosed enabled on the Bluetooth process (Stage-2 Owner LTK hook).

## Google Find Hub Integration

With the LSPosed scope enabled for **Google Find Hub** (`com.google.android.apps.adm`) and **Google Find Hub Integration** turned on under **Settings → Native Integration**, your AirPods appear natively inside Google's Find Hub app with:

- AirPods icon and live map location pin + address
- **Play Sound / Stop Sound** (plays the Charging Case / AirPods sound directly with live ringing state)
- **Find Nearby** handoff

## Native ColorOS Integration

For OPPO / OnePlus / Realme devices running **ColorOS 15 / 16 / 17** (configurable under **Settings → Native Integration**):

- **Fluid Cloud / Live Alert** connection & battery capsule
- **ColorOS 17 Glassy Bottom Popup** with swipe-down-to-dismiss, one-shot open-lid handling, and automatic battery sync
- **Native Bluetooth Settings Injection** (`com.oplus.wirelesssettings`): ANC/Transparency/Adaptive/Off controls, Adaptive Audio slider, Hearing Aid, Transparency Customization, Live Head Gestures, Equalizer, Heart Rate, Camera Control, Find My, and more directly inside system Bluetooth settings
- **Optional Launcher Icon Hide** (still accessible anytime from LSPosed / Vector or Bluetooth settings)

## High Quality Two-Way Audio

Just like on iOS/iPadOS, LibrePods keeps **A2DP stereo audio** active during VoIP calls (WhatsApp, MBWhatsApp, Discord, Telegram, etc.) while streaming the AirPods microphone over **AACP**, instead of degrading audio to low-bitrate HFP/SCO:

- Routes VoIP playback over A2DP via `system_server` (`VoipPlaybackRoute`) and feeds the AACP microphone stream into Android's audio capture pipeline (`CentralVoipMic` + `VirtualMicManager`).
- **Proximity Screen-Off Block:** Blocks `PROXIMITY_SCREEN_OFF_WAKE_LOCK` and `DisplayPowerProximityStateController` during AirPods High Quality Two-Way calls so covering the front camera / proximity sensor does not turn the screen black.
- **Post-Call Stereo & Auto-Resume:** Cleanly re-synchronizes A2DP after call teardown so both earbuds play in stereo again and automatically resumes music if playback was active before the call.
- **Requires LSPosed scope** on **Bluetooth** (`com.android.bluetooth` / `com.google.android.bluetooth`) and **System Framework** (`android` / `system_server`), followed by a reboot.

## Spatial Audio

Head-tracked Spatial Audio is implemented on Android via an Android **HeadTracker HID** (`uhid`) bridge using **Shizuku** or **Root**, streaming live AirPods IMU head-tracking data to Android's native spatializer (plus a real-time 3D Head Gestures & orientation view).

## Heart Rate Monitoring (AirPods Pro 3 and later)

Live Heart Rate Monitoring and **Workout Tracking** are implemented on Android for AirPods Pro 3 and later, including:

- Real-time BPM readout, workout session tracking, and promoted Live Update notifications
- Optional **Health Connect** heart rate sync
- Optional automatic HRM start and high-BPM alerts

## Camera Control

Configure AirPods stem press or press-and-hold to trigger your phone's camera shutter / video recording on any Android device via LibrePods' accessibility service.

# LSPosed / Xposed Scopes Overview

| Feature | Required LSPosed Scope |
| ------- | ---------------------- |
| VendorID Spoofing, Multipoint, Hearing Aid, Transparency Customization, Case Sound / Owner Keep-Alive / Charging Case Sounds | `com.android.bluetooth` (or `com.google.android.bluetooth`) |
| High Quality Two-Way Audio & Proximity Screen-Off Block | `com.android.bluetooth` + **System Framework** (`android`) |
| Bluetooth Settings AirPods Icon | `com.android.settings` (or `com.google.android.settings`) |
| Google Find Hub Integration | `com.google.android.apps.adm` |
| Native ColorOS Integration | `com.android.systemui`, `com.oplus.wirelesssettings`, `com.oplus.melody`, `com.heytap.accessory`, `com.heytap.mydevices`, **System Framework** (`android`) |

> Reboot your device after changing LSPosed scopes for `system_server` / Bluetooth hooks to take effect.

# Installation

- Download the latest **Release** or **Debug** APK from the [GitHub Actions runs](https://github.com/hanslauch325-eng/librepods-find-my/actions/workflows/ci-android.yml) (or build from source).
- [**Android build & setup details**](/android/README.md)
- [**Linux**](/linux/README.md)

# VendorID Spoofing

Turns out, if you change the VendorID in DID Profile to that of Apple, you get access to several special features!

You can do this on Linux by editing the DeviceID in `/etc/bluetooth/main.conf`. Add this line to the config file `DeviceID = bluetooth:004C:0000:0000`. For Android you can enable the `Act as Apple device` setting in the app's settings (shown when Xposed is available and the LibrePods module is enabled).

## Multi-device Connectivity

Up to two devices can be simultaneously connected to AirPods, for audio and control both. Seamless connection switching. The same notification shows up on Apple devices when Android takes over the AirPods as if it were an Apple device ("Move to iPhone"). Android also shows a popup when the other device takes over.

## Accessibility Settings and Hearing Aid

Accessibility settings like customizing transparency mode (amplification, balance, tone, conversation boost, and ambient noise reduction), and loud sound reduction can be configured.

All hearing aid customizations can be done from Android (Linux soon), including setting the audiogram result. The app doesn't provide a way to take a hearing test because it requires much more precision. It is much better to use an already available audiogram result.

# Protocol and Reverse Engineering

Please refer to the Wireshark dissector plugin by Nojus ([@pabloaul](https://github.com/pabloaul)) for more information on the protocols used: [pabloaul/apple-wireshark](https://github.com/pabloaul/apple-wireshark)

The dissector had not been used in LibrePods for most of the implementation; upstream reverse engineered the protocol independently before this dissector was made. Many advanced features including two-way high quality audio, spatial audio, and Find My / FMNA build upon community reverse-engineering efforts.

# Use of AI

Parts of this project (including the Head Gestures UI/logic, Xposed native/framework hooks, Find My / Find Hub / ColorOS integrations, and diagnostic tools) were developed with AI assistance alongside manual engineering and hardware testing.

Some parts of the UI components were borrowed from [Kyant0's demo app](https://github.com/Kyant0/AndroidLiquidGlass/tree/master/catalog), which is licensed under [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0).

# Supporters

A huge thank you to everyone supporting the project!

<table>
  <tr>
    <td align="center">
      <a href="https://github.com/davdroman">
        <img src="https://github.com/davdroman.png?size=48" width="48" height="48"alt="davdroman"/><br />
        @davdroman
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/tedsalmon">
        <img src="https://github.com/tedsalmon.png?size=48" width="48" height="48"alt="tedsalmon"/><br />
        @tedsalmon
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/wiless">
        <img src="https://github.com/wiless.png?size=48" width="48" height="48"alt="wiless"/><br />
        @wiless
      </a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <a href="https://github.com/SmartMsg">
        <img src="https://github.com/SmartMsg.png?size=48" width="48" height="48"alt="SmartMsg"/><br />
        @SmartMsg
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/lunaroyster">
        <img src="https://github.com/lunaroyster.png?size=48" width="48" height="48"alt="lunaroyster"/><br />
        @lunaroyster
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/ressiwage">
        <img src="https://github.com/ressiwage.png?size=48" width="48" height="48"alt="ressiwage"/><br />
        @ressiwage
      </a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <a href="https://github.com/kkjdroid">
        <img src="https://github.com/kkjdroid.png?size=48" width="48" height="48"alt="kkjdroid"/><br />
        @kkjdroid
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/CitrusJoules">
        <img src="https://github.com/CitrusJoules.png?size=48" width="48" height="48"alt="CitrusJoules"/><br />
        @CitrusJoules
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/DanielReyesDev">
        <img src="https://github.com/DanielReyesDev.png?size=48" width="48" height="48"alt="DanielReyesDev"/><br />
        @DanielReyesDev
      </a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <a href="https://github.com/sumitduster">
        <img src="https://github.com/sumitduster.png?size=48" width="48" height="48"alt="sumitduster"/><br />
        @sumitduster
      </a>
    </td>
    <td align="center">
      <a href="https://github.com/GrifTheDev">
        <img src="https://github.com/GrifTheDev.png?size=48" width="48" height="48"alt="GrifTheDev"/><br />
        @GrifTheDev
      </a>
    </td>
  </tr>
</table>

# Special Thanks
- @tyalie for making the first documentation on the protocol! ([tyalie/AAP-Protocol-Definition](https://github.com/tyalie/AAP-Protocol-Defintion))
- @rithvikvibhu and folks over at lagrangepoint for helping with the hearing aid feature ([gist](https://gist.github.com/rithvikvibhu/45e24bbe5ade30125f152383daf07016))
- @devnoname120 for helping with the first root patch
- @timgromeyer for making the first version of the linux app
- @hackclub for hosting [High Seas](https://highseas.hackclub.com) and [Low Skies](https://low-skies.hackclub.com)!
- Of course, everyone who has contributed to the project in any way, including by testing, sharing feedback, or just showing interest!

# Alternates for other platforms:
- CAPod - A companion app for AirPods on Android. ([play store](https://play.google.com/store/apps/details?id=eu.darken.capod) | [source code](https://github.com/d4rken-org/capod)). Use this if you're using Android version 16 QPR3 or below and are not rooted.
- MagicPods for Steam Deck ([website](https://magicpods.app/steamdeck/))
- MagicPods - if you're looking for "LibrePods for Windows"  ([ms store](https://apps.microsoft.com/store/detail/9P6SKKFKSHKM) [installer](https://magicpods.app/installer/MagicPods.appinstaller) | [website](https://magicpods.app/))

# Star History

<a href="https://www.star-history.com/?repos=librepods-org%2Flibrepods&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=librepods-org/librepods&type=date&theme=dark&legend=top-left&sealed_token=CS9QF2Wcx-_EN6M7lBhwvTa2WBd5eB8FbQa5FWt3SV14v1OcQdy2aCGsXxHoytVaoylP_pTxj1h2U-odoXDV_EwTqMxM-MQwG_WpvV_1g_yH-Jh3ux2BuWCmS98LxLqfox2ibLOlFDHu_-geTLFsTmqTc1SjX6-NYxVHXF5DaqnxFOAyjLPL5_WtXVew" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=librepods-org/librepods&type=date&legend=top-left&sealed_token=CS9QF2Wcx-_EN6M7lBhwvTa2WBd5eB8FbQa5FWt3SV14v1OcQdy2aCGsXxHoytVaoylP_pTxj1h2U-odoXDV_EwTqMxM-MQwG_WpvV_1g_yH-Jh3ux2BuWCmS98LxLqfox2ibLOlFDHu_-geTLFsTmqTc1SjX6-NYxVHXF5DaqnxFOAyjLPL5_WtXVew" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=librepods-org/librepods&type=date&legend=top-left&sealed_token=CS9QF2Wcx-_EN6M7lBhwvTa2WBd5eB8FbQa5FWt3SV14v1OcQdy2aCGsXxHoytVaoylP_pTxj1h2U-odoXDV_EwTqMxM-MQwG_WpvV_1g_yH-Jh3ux2BuWCmS98LxLqfox2ibLOlFDHu_-geTLFsTmqTc1SjX6-NYxVHXF5DaqnxFOAyjLPL5_WtXVew" />
 </picture>
</a>

# License

LibrePods - AirPods liberated from Apple’s ecosystem
Copyright (C) 2025 LibrePods contributors

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.

# Trademark Notice

The GPL does not grant any rights to use the LibrePods name, logo, or branding. The LibrePods name and logo may not be used for software, websites, domains, products, services, or other projects in a manner that suggests affiliation with, endorsement by, or association with the official LibrePods project without prior permission.

If you see any misuse of the LibrePods name or logo, please report it to [me@kavish.xyz](mailto:me@kavish.xyz).

The SF Pro font used in the Android app is the property of Apple Inc.. This will be removed in future versions of the app and replaced with an open alternative soon.

AirPods, AirPods Pro, AirPods Max, and the AirPods logo are trademarks of Apple Inc. The LibrePods project is not affiliated with or endorsed by Apple Inc. in any way.
