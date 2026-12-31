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
import android.util.Base64;
import android.util.Log;

import me.kavishdevar.librepods.findmy.AnisetteHeaders;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Anisette headers from the emulated Mac, wired into the {@link AnisetteHeaders} seam.
 *
 * <p>Lifecycle deliberately follows this order because Apple's ADI library expects its state:
 * <ol>
 *   <li>Obtain CoreADI ({@link MacCoreAdiFetcher}) - first time via a range request against
 *       iTunes 12.8.3, afterwards stored and verified at {@link MacAdiPaths#coreAdiFile}</li>
 *   <li>Open the emulator ({@link RemoteMacAdi}) and feed in the files from
 *       {@link MacAdiPaths#storeDir} - otherwise it looks like a <em>new</em> Mac</li>
 *   <li>Provision on first run ({@link MacProvisioning}), then persist the store back to disk</li>
 *   <li>Fetch headers and persist the store again</li>
 * </ol>
 *
 * <p><b>Why provisioning has its own lock.</b> Two concurrent requests against an unprovisioned
 * identity would both start a handshake, but Apple assigns a device ID only once (second attempt:
 * HTTP 433 / -29002). The lock covers the entire flow, and provisioning status is re-checked after
 * acquiring it—the second caller then sees an already-provisioned Mac.
 */
public final class MacAdiAnisetteHeaders implements AnisetteHeaders {

    private static final String TAG = "MacAdiAnisette";

    /** A snapshot is valid briefly so consecutive reads for one request see the same values. */
    private static final long SNAPSHOT_TTL_MS = 1500L;

    /** Only one provisioning run at a time—process-wide, not per instance. */
    private static final Object PROVISION_LOCK = new Object();

    private final Context context;
    private final Object lock = new Object();

    private RemoteMacAdi adi;
    private MacIdentity identity;
    private Map<String, String> snapshot;
    private long snapshotAt;
    private boolean rebindTried;

    public MacAdiAnisetteHeaders(final Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public String headersJson(final boolean withClientInfo, final String serial) {
        try {
            return toJson(snapshot(false));
        } catch (final MacAdi.NotProvisionedException e) {
            throw new IllegalStateException("ADI not provisioned: " + e.getMessage(), e);
        } catch (final IOException e) {
            throw new IllegalStateException("CoreADI: " + e.getMessage(), e);
        } catch (final MacCoreAdiFetcher.FetchException e) {
            throw new IllegalStateException("CoreADI: " + e.getMessage(), e);
        }
    }

    /**
     * A complete set of Anisette headers.
     *
     * @param bypassCache for the on-device test: forces a real Unicorn run so two calls are
     *                    genuinely two executions rather than two cache hits
     */
    public Map<String, String> snapshot(final boolean bypassCache)
            throws IOException, MacAdi.NotProvisionedException,
            MacCoreAdiFetcher.FetchException {
        synchronized (this.lock) {
            final long now = System.currentTimeMillis();
            if (!bypassCache && this.snapshot != null && now - this.snapshotAt < SNAPSHOT_TTL_MS) {
                return this.snapshot;
            }

            final Map<String, String> fresh = generate();
            this.snapshot = fresh;
            this.snapshotAt = now;
            return fresh;
        }
    }

    private Map<String, String> generate()
            throws IOException, MacAdi.NotProvisionedException,
            MacCoreAdiFetcher.FetchException {
        RemoteMacAdi opened = ensureOpen();

        final MacAdi.Headers generated;
        try {
            generated = opened.headers(MacAdi.ANONYMOUS_DS_ID);
        } catch (final MacAdi.EmulatorDiedException died) {
            opened = rebindAfterDeath(died);
            final MacAdi.Headers afterRebind = opened.headers(MacAdi.ANONYMOUS_DS_ID);
            saveStore(opened);
            return headersFrom(afterRebind);
        } catch (final MacAdi.NotProvisionedException notYet) {
            provision(opened);
            final MacAdi.Headers afterProvision = opened.headers(MacAdi.ANONYMOUS_DS_ID);
            saveStore(opened);
            return headersFrom(afterProvision);
        }

        // Persist before returning: the next process start depends on this state, and a crash
        // after this line must not lose provisioning.
        saveStore(opened);
        return headersFrom(generated);
    }

    /**
     * Opens the emulator, loads the persisted store into it, and loads the device identity.
     *
     * <p>The first call can take 10–30 s: downloading CoreADI, starting the process, and
     * provisioning. Therefore call only from a background thread.
     */
    private RemoteMacAdi ensureOpen() throws IOException, MacCoreAdiFetcher.FetchException {
        synchronized (this.lock) {
            if (this.adi != null && !this.adi.isGone()) {
                return this.adi;
            }
            if (this.adi != null) {
                this.adi.close();
                this.adi = null;
            }

            final File library = MacAdiPaths.coreAdiFile(this.context);
            // Loads/fetches CoreADI, verifies both SHA-256 pins, and writes the file.
            Log.i(TAG, "CoreADI: ensure (" + library + ")");
            MacCoreAdiFetcher.ensure(library);
            Log.i(TAG, "CoreADI: present, " + library.length() + " B");

            Log.i(TAG, "opening the emulator process");
            final RemoteMacAdi opened = RemoteMacAdi.open(this.context, library);
            Log.i(TAG, "emulator process bound");

            // Load the store BEFORE the first header call—otherwise the library treats the
            // machine as unprovisioned and Apple sees a brand-new Mac.
            final File storeDir = MacAdiPaths.storeDir(this.context);
            final File[] stored = storeDir.listFiles();
            if (stored != null) {
                for (final File file : stored) {
                    if (file.isFile() && !file.getName().endsWith(".partial")) {
                        opened.storePut(file.getName(), MacCoreAdiFetcher.readFile(file));
                    }
                }
            }

            final MacIdentity loaded = ensureIdentity();
            opened.setHostUuid(hexToBytes(loaded.hostUuid()));

            this.adi = opened;
            this.identity = loaded;
            return opened;
        }
    }

    /**
     * Loads (or generates) the device identity without opening the emulator.
     *
     * <p>Login queries it <em>before</em> the first header call ({@code identityJson}) because
     * {@code uid}/{@code devid} must be passed to the account. If it were only loaded when
     * opening the emulator, the first login would receive {@code null} and FindMy.py would invent
     * a random UUID.
     */
    private MacIdentity ensureIdentity() throws IOException {
        synchronized (this.lock) {
            if (this.identity == null) {
                MacIdentity loaded = MacIdentity.load(MacAdiPaths.identityDir(this.context));
                if (loaded == null) {
                    loaded = MacIdentity.generate();
                    loaded.save(MacAdiPaths.identityDir(this.context));
                }
                this.identity = loaded;
            }
            return this.identity;
        }
    }

    /** Provisions exactly once, even when multiple threads arrive concurrently. */
    private void provision(final RemoteMacAdi opened)
            throws IOException, MacAdi.NotProvisionedException {
        synchronized (PROVISION_LOCK) {
            try {
                // Another thread got here first.
                opened.headers(MacAdi.ANONYMOUS_DS_ID);
                return;
            } catch (final MacAdi.NotProvisionedException expected) {
                // Expected case handled by this branch.
            }

            try {
                new MacProvisioning(this.identity, opened).provision();
            } catch (final AdiProvisioning.ProvisioningException e) {
                // Include Apple's ADI codes (-80009 "MID is invalid", -29002 "already provisioned")
                // in the message: they distinguish an emulator failure from an identity issue, and
                // only the latter requires generating a new Mac.
                throw new IllegalStateException("provisioning failed: " + e.getMessage(), e);
            }

            saveStore(opened);
        }
    }

    /** Writes store files atomically back to disk—without this, state is lost on restart. */
    private void saveStore(final MacAdi adi) throws IOException {
        final File storeDir = MacAdiPaths.storeDir(this.context);
        for (final Map.Entry<String, byte[]> entry : adi.storeFiles().entrySet()) {
            final File target = new File(storeDir, entry.getKey());
            final File partial = new File(storeDir, entry.getKey() + ".partial");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(partial)) {
                out.write(entry.getValue());
                out.getFD().sync();
            }
            if (!FileReplace.moveOver(partial, target)) {
                throw new IOException("could not replace " + target);
            }
        }
    }

    /** Single rebind attempt after an emulator crash; a second retry is not worthwhile. */
    private RemoteMacAdi rebindAfterDeath(final RuntimeException died)
            throws IOException, MacCoreAdiFetcher.FetchException {
        Log.w(TAG, "the emulated Mac died during a call", died);
        if (this.rebindTried) {
            throw new IllegalStateException(
                    "the emulated Mac died twice; not retrying", died);
        }
        this.rebindTried = true;
        synchronized (this.lock) {
            if (this.adi != null) {
                this.adi.close();
                this.adi = null;
            }
        }
        return ensureOpen();
    }

    private Map<String, String> headersFrom(final MacAdi.Headers generated) {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Apple-I-MD", Base64.encodeToString(generated.oneTimePassword, Base64.NO_WRAP));
        headers.put("X-Apple-I-MD-M", Base64.encodeToString(generated.machineId, Base64.NO_WRAP));
        headers.put("X-Apple-I-MD-RINFO", Long.toString(generated.routing));

        if (this.identity != null) {
            headers.put("X-Mme-Device-Id", this.identity.deviceId());
            headers.put("X-Apple-I-MD-LU", Base64.encodeToString(
                    this.identity.localUserUuid().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    Base64.NO_WRAP));
            headers.put("X-Apple-I-SRL-NO", this.identity.serial());
        }

        // The three time/locale headers belong on every request; without them Apple responds
        // unexpectedly, and they must be consistent with each other (hence in the same snapshot).
        headers.put("X-Apple-I-Client-Time", isoNow());
        headers.put("X-Apple-I-TimeZone", TimeZone.getDefault().getID());
        headers.put("X-Apple-Locale", Locale.getDefault().toLanguageTag());
        headers.put("X-MMe-Client-Info", MacIdentity.CLIENT_INFO);
        return headers;
    }

    private static String toJson(final Map<String, String> headers) {
        final JSONObject json = new JSONObject();
        try {
            for (final Map.Entry<String, String> entry : headers.entrySet()) {
                json.put(entry.getKey(), entry.getValue());
            }
        } catch (final JSONException e) {
            throw new IllegalStateException("could not build the header map", e);
        }
        return json.toString();
    }

    private static String isoNow() {
        final SimpleDateFormat format =
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }

    private static byte[] hexToBytes(final String hex) {
        final int length = hex.length() / 2;
        final byte[] out = new byte[length];
        for (int i = 0; i < length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /**
     * Identity of the provisioned Mac so the login claims the same machine.
     *
     * <p>Without this, FindMy.py fills client info, User-Agent, and serial from its own defaults
     * ({@code 0FINDMYPY001})—a different machine than the one generating the OTP here. Apple
     * rejects that at the {@code init} step with {@code ec=-22410}.
     */
    @Override
    public String identityJson() {
        MacIdentity current = this.identity;
        if (current == null) {
            try {
                current = ensureIdentity();
            } catch (final IOException e) {
                Log.w(TAG, "could not load the device identity", e);
            }
        }
        final JSONObject json = new JSONObject();
        try {
            json.put("serial", current != null ? current.serial() : "0PENTAGV0000");
            // **The machine's IDs.** Without them, FindMy.py invents a random device UUID—and an
            // account sending different IDs alongside our X-Apple-I-MD-M is a shape no real Mac
            // produces. Apple rejects it at the init step.
            if (current != null) {
                json.put("uid", current.localUserUuid());
                json.put("devid", current.deviceId());
            }
            json.put("deviceName", "MacBook Pro");
            json.put("model", MacIdentity.MODEL);
            json.put("osName", MacIdentity.OS_NAME);
            json.put("osVersion", MacIdentity.OS_VERSION);
            json.put("osBuild", MacIdentity.OS_BUILD);
            json.put("cfnetwork", MacIdentity.CFNETWORK);
            // Login reports a different Darwin version than provisioning; both are defined in
            // MacIdentity, and the difference is intentional (see there).
            json.put("darwin", MacIdentity.LOGIN_DARWIN);
        } catch (final JSONException e) {
            return null;
        }
        return json.toString();
    }

    /** Releases the emulated Mac process. */
    public void close() {
        synchronized (this.lock) {
            if (this.adi != null) {
                this.adi.close();
                this.adi = null;
            }
            this.snapshot = null;
        }
    }
}
