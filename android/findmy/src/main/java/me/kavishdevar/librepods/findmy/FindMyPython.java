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

package me.kavishdevar.librepods.findmy;

import android.content.Context;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

/**
 * Bridge to the embedded CPython runtime.
 *
 * Java instead of Kotlin so this module stays lean: the Chaquopy stack already brings plenty
 * along, and an additional Kotlin toolchain would just be another path that can break.
 *
 * <p>{@link #runSmokeTest(Context)} blocks (Chaquopy extracts the Python assets on first start),
 * so call it only from a background thread.
 */
public final class FindMyPython {

    private static final String BRIDGE_MODULE = "librepods_findmy_bridge";

    /**
     * The single central Anisette header source.
     *
     * <p>Registered on first start rather than waiting for a sign-in attempt, so the dummy-header
     * placeholder is never left in place.
     */
    private static volatile AnisetteHeaders anisette;

    private FindMyPython() {
    }

    /** Starts CPython if not already started. Idempotent and thread-safe. */
    public static synchronized void ensureStarted(Context context) {
        if (!Python.isStarted()) {
            Python.start(new AndroidPlatform(context.getApplicationContext()));
        }
        if (anisette == null) {
            // Only initialized here, not in a constructor: this class pulls in the emulator path.
            anisette = new me.kavishdevar.librepods.findmy.macadi.MacAdiAnisetteHeaders(context);
            registerAnisette(context, anisette);
        }
    }

    /** The active Anisette source ({@code null} until {@link #ensureStarted} has run). */
    public static AnisetteHeaders anisette() {
        return anisette;
    }

    private static void registerAnisette(Context context, AnisetteHeaders source) {
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        module.callAttr("set_header_source", PyObject.fromJava(source));
    }

    public static boolean isStarted() {
        return Python.isStarted();
    }

    /**
     * Runs {@code run_smoke_test()} and returns the multi-line status report.
     *
     * <p>Blocking. The Python side catches every individual failure, so a report is normally
     * always returned—an exception here means module import or CPython startup itself failed.
     */
    public static String runSmokeTest(Context context) {
        ensureStarted(context);
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        return module.callAttr("run_smoke_test").toString();
    }

    /**
     * Calls a JSON entry-point function on the bridge and returns its JSON response.
     *
     * <p>Blocking—always call from a background thread. The Python side catches every error and
     * replies with {@code {"ok": false, "code": ...}}; an exception here means module import or
     * CPython itself failed.
     */
    public static String callJson(Context context, String function, Object... args) {
        ensureStarted(context);
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        return module.callAttr(function, args).toString();
    }

    /**
     * Sets the app storage directory for device identity.
     *
     * <p>On desktop, {@code exporter.device} derives its paths from the user profile; on Android
     * there is no sensible home directory, so every path is directed here. Blocking—call from a
     * background thread.
     */
    public static void setStorageDir(Context context, String path) {
        ensureStarted(context);
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        module.callAttr("set_storage_dir", path);
    }

    /**
     * Registers the Anisette header source. Passing {@code null} unregisters it.
     *
     * <p>Python calls {@link AnisetteHeaders#headersJson(boolean, String)} synchronously; this
     * registration is the integration seam wired to {@code :macadi}.
     */
    public static void setAnisetteHeaderSource(Context context, AnisetteHeaders source) {
        ensureStarted(context);
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        if (source == null) {
            // fromJava(null) produces Python None.
            module.callAttr("set_header_source", PyObject.fromJava(null));
        } else {
            module.callAttr("set_header_source", PyObject.fromJava(source));
        }
    }
}
