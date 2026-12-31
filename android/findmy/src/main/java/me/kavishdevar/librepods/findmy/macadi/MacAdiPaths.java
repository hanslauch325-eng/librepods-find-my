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

import android.content.Context;

import java.io.File;

/**
 * Where the emulated Mac stores its state: <em>one</em> single source of truth for all paths.
 *
 * <p><b>Why a dedicated class.</b> In both the main process and the isolated {@code :macadi}
 * process, {@link Context#getFilesDir()} points to the same directory. As long as both sides
 * derive their paths here, they cannot diverge—which would be costly: an emulator that cannot find
 * its {@code store/} looks like a <em>new</em> Mac, and Apple provisions a device ID only once
 * (response 433 / -29002).
 *
 * <p><b>What lives here.</b> Following the OpenTagViewer layout:
 * <ul>
 *   <li>{@link #coreAdiFile} - Apple's CoreADI, downloaded once from Apple and verified via SHA-256</li>
 *   <li>{@link #identityFile} - {@code identity.json}: device ID, serial number, route</li>
 *   <li>{@link #storeDir} - {@code store/}: the ADI store ({@code adi.pb} and per-user blobs)</li>
 *   <li>{@link #provisioningDir} - the path passed to {@code ADISetProvisioningPath}</li>
 * </ul>
 *
 * <p><b>Auto-Backup.</b> This directory is excluded in {@code :app}'s {@code backup_rules.xml} and
 * {@code data_extraction_rules.xml}—a restore must not duplicate a provisioned identity. Anyone
 * renaming this folder must update both rule files as well.
 */
public final class MacAdiPaths {

    /** Relative to {@code filesDir}; the backup rules reference this exact path. */
    public static final String RELATIVE_DIR = "findmy/adi";

    private static final String CORE_ADI_NAME = "libCoreADI.so";
    private static final String IDENTITY_NAME = "identity.json";
    private static final String STORE_NAME = "store";

    private MacAdiPaths() {
    }

    /** The base directory; created if missing. */
    public static File dir(final Context context) {
        final File dir = new File(context.getFilesDir(), RELATIVE_DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        return dir;
    }

    /** Apple's macOS CoreADI, as stored by {@link MacCoreAdiFetcher}. */
    public static File coreAdiFile(final Context context) {
        return new File(dir(context), CORE_ADI_NAME);
    }

    /** {@code identity.json} alongside {@code store/}. */
    public static File identityFile(final Context context) {
        return new File(dir(context), IDENTITY_NAME);
    }

    /**
     * The directory for {@code MacIdentity}—it takes a directory rather than a file, and writes
     * {@code identity.json} inside it itself.
     */
    public static File identityDir(final Context context) {
        return dir(context);
    }

    /** The ADI store. */
    public static File storeDir(final Context context) {
        final File store = new File(dir(context), STORE_NAME);
        if (!store.isDirectory() && !store.mkdirs()) {
            throw new IllegalStateException("cannot create " + store);
        }
        return store;
    }

    /**
     * The path for {@code ADISetProvisioningPath}.
     *
     * <p>The ADI library writes its own state here—logged as {@code files/adi-provisioning-state}
     * in OpenTagViewer. Deliberately in the same directory as the store so the backup exclusion
     * covers both.
     */
    public static File provisioningDir(final Context context) {
        return dir(context);
    }
}
