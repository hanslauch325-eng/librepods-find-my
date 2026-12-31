/*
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
*/

package me.kavishdevar.librepods.findmy.macadi;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * On-device test for the emulated Mac—without an Apple ID login.
 *
 * <p>Four verifications, each logged individually so any failure pinpoints the cause:
 * <ol>
 *   <li>Process isolation: the service runs in {@code :macadi} with its own PID</li>
 *   <li>CoreADI and provisioning state live under {@code filesDir/findmy/adi/}</li>
 *   <li>Two <em>real</em> header fetches (cache bypassed) report the same machine</li>
 *   <li>The bridge sees those headers (verified by the caller via {@code bridge_selftest})</li>
 * </ol>
 *
 * <p><b>Header values are logged truncated</b>—length plus prefix and suffix. A full
 * {@code X-Apple-I-MD} in the log is a live OTP that could end up in a screenshot; length and
 * agreement across two runs prove the same thing.
 */
public final class MacAdiAnisetteTest {

    private static final String TAG = "MacAdiAnisetteTest";

    private MacAdiAnisetteTest() {
    }

    /** Blocking (download, provisioning, Unicorn)—run only on a background thread. */
    public static String run(final Context context) {
        Log.i(TAG, "run() started");
        final StringBuilder report = new StringBuilder();

        // --- Check 3 first: starts the service and provisions on first run ------------------
        MacAdiAnisetteHeaders anisette = null;
        boolean borrowedFromBridge = false;
        Map<String, String> first = null;
        Map<String, String> second = null;
        try {
            // **Use the central instance, not a separate one.** The service holds a single
            // emulator handle; if a second client closes it, the first one is left without it
            // ("the emulated Mac has not been opened").
            final me.kavishdevar.librepods.findmy.AnisetteHeaders central =
                    me.kavishdevar.librepods.findmy.FindMyPython.anisette();
            if (central instanceof MacAdiAnisetteHeaders) {
                anisette = (MacAdiAnisetteHeaders) central;
                borrowedFromBridge = true;
            } else {
                anisette = new MacAdiAnisetteHeaders(context);
            }

            Log.i(TAG, "first snapshot: begin");
            final long startFirst = System.currentTimeMillis();
            first = anisette.snapshot(true);
            Log.i(TAG, "first snapshot: done in "
                    + (System.currentTimeMillis() - startFirst) + " ms");
            final long firstMs = System.currentTimeMillis() - startFirst;

            final long startSecond = System.currentTimeMillis();
            second = anisette.snapshot(true);
            final long secondMs = System.currentTimeMillis() - startSecond;

            final String md1 = first.get("X-Apple-I-MD");
            final String md2 = second.get("X-Apple-I-MD");
            final String machine1 = first.get("X-Apple-I-MD-M");
            final String machine2 = second.get("X-Apple-I-MD-M");

            final boolean sameMachine = machine1 != null && machine1.equals(machine2);
            report.append("3) two live header runs (cache bypassed)\n");
            report.append("   Run 1: ").append(firstMs).append(" ms   Run 2: ")
                    .append(secondMs).append(" ms\n");
            // For rotation checks a hash matters, not head/tail: Base64 of a 28-byte OTP often
            // shares a stable prefix so two distinct codes look identical when truncated.
            report.append("   X-Apple-I-MD     1: ").append(shorten(md1))
                    .append("  sha8=").append(sha8(md1)).append('\n');
            report.append("   X-Apple-I-MD     2: ").append(shorten(md2))
                    .append("  sha8=").append(sha8(md2)).append('\n');
            report.append("   X-Apple-I-MD-M   1: ").append(shorten(machine1)).append('\n');
            report.append("   X-Apple-I-MD-M   2: ").append(shorten(machine2)).append('\n');
            report.append("   MD-M identical: ").append(sameMachine ? "yes" : "NO").append('\n');
            report.append("   RINFO=").append(first.get("X-Apple-I-MD-RINFO"))
                    .append("  LU=").append(shorten(first.get("X-Apple-I-MD-LU")))
                    .append("  deviceId=").append(shorten(first.get("X-Mme-Device-Id")))
                    .append('\n');
            report.append("   ClientInfo=").append(first.get("X-MMe-Client-Info")).append('\n');
            report.append("   ").append(sameMachine && notEmpty(md1) && notEmpty(machine1)
                    ? "OK" : "FAIL").append('\n');
        } catch (final RuntimeException | java.io.IOException
                | MacCoreAdiFetcher.FetchException e) {
            Log.e(TAG, "header runs failed", e);
            report.append("3) two live header runs: FAIL ")
                    .append(e.getClass().getSimpleName()).append(": ").append(e.getMessage())
                    .append('\n');
        }

        // --- Check 1: dedicated process -----------------------------------------------------
        report.append("1) Process isolation\n");
        final int appPid = Process.myPid();
        final int servicePid = servicePid(context);
        report.append("   App-PID=").append(appPid).append("  :macadi-PID=").append(servicePid)
                .append('\n');
        report.append("   ").append(servicePid > 0 && servicePid != appPid ? "OK" : "FAIL")
                .append('\n');

        // --- Check 2: CoreADI and state -----------------------------------------------------
        report.append("2) CoreADI and provisioning state under ")
                .append(MacAdiPaths.RELATIVE_DIR).append('\n');
        final File library = MacAdiPaths.coreAdiFile(context);
        boolean hashOk = false;
        String hashDetail = "missing";
        if (library.isFile()) {
            try {
                final String actual = MacCoreAdiFetcher.sha256(MacCoreAdiFetcher.readFile(library));
                hashOk = actual.equals(MacCoreAdi.BUILD_SHA256);
                hashDetail = shorten(actual) + (hashOk ? " (pin ok)" : " (pin MISMATCH)");
            } catch (final java.io.IOException e) {
                hashDetail = e.getClass().getSimpleName();
            }
        }
        final File identity = MacAdiPaths.identityFile(context);
        final File storeDir = MacAdiPaths.storeDir(context);
        final String[] stored = storeDir.list();
        final int storeCount = stored == null ? 0 : stored.length;

        report.append("   CoreADI: ").append(library.isFile() ? library.length() + " B" : "missing")
                .append("  SHA-256=").append(hashDetail).append('\n');
        report.append("   identity.json: ").append(identity.isFile() ? identity.length() + " B" : "missing")
                .append("   store/: ").append(storeCount).append(" file(s)\n");
        report.append("   ").append(library.isFile() && hashOk && identity.isFile() && storeCount > 0
                ? "OK" : "FAIL").append('\n');

        // Only close what this test opened itself.
        if (anisette != null && !borrowedFromBridge) {
            anisette.close();
        }

        // Check 4: the Python bridge must see the same headers. `run_smoke_test` includes
        // `bridge_selftest`, whose "registered Anisette source (live)" check fails if placeholders
        // are still in use.
        report.append("4) Bridge (bridge_selftest against registered source)\n");
        try {
            final String smoke = me.kavishdevar.librepods.findmy.FindMyPython
                    .runSmokeTest(context);
            boolean any = false;
            for (final String line : smoke.split("\n")) {
                final String trimmed = line.trim();
                if (trimmed.startsWith("OK   registered")
                        || trimmed.startsWith("FAIL registered")
                        || trimmed.startsWith("OK   BridgeAnisette")
                        || trimmed.startsWith("FAIL BridgeAnisette")) {
                    report.append("   ").append(trimmed).append('\n');
                    any = true;
                }
            }
            if (!any) {
                report.append("   FAIL: no bridge lines in report\n");
            }
        } catch (final Throwable e) {
            Log.e(TAG, "bridge check failed", e);
            report.append("   FAIL ").append(e.getClass().getSimpleName()).append(": ")
                    .append(e.getMessage()).append('\n');
        }
        //
        // Also log line by line: the report sits below the visible area on the debug screen, and
        // on failure it is the exact diagnostic needed.
        for (final String line : report.toString().split("\n")) {
            Log.i(TAG, line);
        }
        return report.toString();
    }

    /** Service PID from our own process list—no cross-app query needed. */
    private static int servicePid(final Context context) {
        final ActivityManager manager =
                (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return 0;
        final List<ActivityManager.RunningServiceInfo> running =
                manager.getRunningServices(Integer.MAX_VALUE);
        if (running == null) return 0;
        for (final ActivityManager.RunningServiceInfo info : running) {
            if (MacAdiService.class.getName().equals(info.service.getClassName())) {
                return info.pid;
            }
        }
        return 0;
    }

    private static boolean notEmpty(final String value) {
        return value != null && !value.isEmpty();
    }

    /**
     * First eight hex characters of a value's SHA-256.
     *
     * <p>Proves a <em>change</em> without revealing the value—which is the exact question for the
     * OTP: does it rotate over the minute, or is the emulator clock stuck?
     */
    private static String sha8(final String value) {
        if (value == null) return "-";
        try {
            final byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            final StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (final Exception e) {
            return "?";
        }
    }

    /** Length plus prefix and suffix—enough for a screenshot without exposing the value. */
    private static String shorten(final String value) {
        if (value == null) return "null";
        if (value.length() <= 10) return "len=" + value.length() + " " + value;
        return "len=" + value.length() + " "
                + value.substring(0, 4) + "…" + value.substring(value.length() - 4);
    }
}
