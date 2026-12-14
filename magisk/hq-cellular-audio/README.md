# LibrePods HQ cellular audio module

This experimental module overlays the FOSS debug APK into `/system/priv-app` and installs the privileged permission allowlist. It targets KernelSU with a system overlay metamodule and Magisk-compatible installers.

## Build

From the `android` directory, run:

```powershell
.\gradlew.bat :app:packageHqCellularAudioModule
```

The ZIP is written to `android/app/build/outputs/hq-cellular-module/`. Install it from the KernelSU or Magisk manager, then reboot so Package Manager sees the APK and permission allowlist together. The existing user-installed APK can remain as the data update for the same package and signing key.

After reboot, inspect `dumpsys package me.kavishdevar.librepods` and verify the actual grants before enabling the HQ toggle. Grant `RECORD_AUDIO` through Android's runtime permission UI; the module does not silently grant that dangerous permission.

## Runtime limitations

The module only provides the privileged-app installation path. It does not grant platform signature permissions, provide the missing native A2DP-suspend policy hook, or prove that this ROM exposes `VOICE_DOWNLINK` and `CALL_ASSISTANT` to this APK. The app fails closed if protected route creation or device selection fails. Keep the experimental toggle off unless the exact permission grants and both audio directions have been verified on the target ROM. Emergency calls are excluded by the app's Telecom check.
