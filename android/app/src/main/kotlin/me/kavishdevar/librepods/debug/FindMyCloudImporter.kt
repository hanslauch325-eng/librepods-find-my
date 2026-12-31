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

package me.kavishdevar.librepods.debug

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.findmy.AnisetteHeaders
import me.kavishdevar.librepods.findmy.FindMyPython

/**
 * Boundary to the iCloud escrow.
 *
 * Intentionally uses only JSON strings and primitives: no `PyObject` instances, no `AppleAccount`,
 * and no 2FA method objects cross into Kotlin. The active session lives in Python and is
 * discarded by [resetSession].
 *
 * Every method returns a JSON object:
 * ```
 * { "ok": true,  ... }
 * { "ok": false, "code": "<code>", "message": "<without secrets>" }
 * ```
 */
interface FindMyCloudImporter {

    /** Signs in. `status` is `authenticated`, `needs_2fa` (with method list), or an error. */
    suspend fun login(appleId: String, password: String): String

    /** Triggers the trusted-device prompt or SMS for the selected method. */
    suspend fun request2fa(methodIndex: Int): String

    /** Verifies the code; returns `dsid`, `searchPartyToken`, and the escrow devices. */
    suspend fun submit2fa(methodIndex: Int, code: String): String

    /** Decrypts the BeaconStore with the iPhone passcode. Output matches [FindMyKeyImport]. */
    suspend fun exportBeacons(devicePasscode: String, escrowRecordId: String? = null): String

    /** Discards the session and account. */
    suspend fun resetSession(): String
}

/**
 * Implementation backed by the embedded Python bridge (`librepods_findmy_bridge`).
 *
 * All calls run on [Dispatchers.IO]: the first Python startup unpacks the Chaquopy assets,
 * and every network call blocks.
 */
class PythonFindMyCloudImporter(
    private val context: Context,
    /**
     * For tests only: an alternate Anisette source.
     *
     * In normal operation this stays `null` — `FindMyPython.ensureStarted` centrally registers
     * `MacAdiAnisetteHeaders`, and a second set of dummy headers would be the exact bug that
     * centralized registration is meant to prevent.
     */
    private val anisette: AnisetteHeaders? = null
) : FindMyCloudImporter {

    private suspend fun call(function: String, vararg args: Any?): String =
        withContext(Dispatchers.IO) {
            runCatching {
                // Identity and caches belong in app storage, not in the user profile.
                FindMyPython.setStorageDir(context, context.filesDir.absolutePath + "/findmy")
                anisette?.let { FindMyPython.setAnisetteHeaderSource(context, it) }
                FindMyPython.callJson(context, function, *args)
            }.getOrElse { error ->
                // Even CPython startup or module import failed. Build with JSONObject so
                // quotes/newlines in exception messages never corrupt JSON parsing in the UI.
                org.json.JSONObject()
                    .put("ok", false)
                    .put("code", "bridge_failure")
                    .put("message", "${error.javaClass.simpleName}: ${error.message ?: "unknown error"}")
                    .toString()
            }
        }

    override suspend fun login(appleId: String, password: String): String =
        call("login", appleId, password)

    override suspend fun request2fa(methodIndex: Int): String =
        call("request_2fa", methodIndex)

    override suspend fun submit2fa(methodIndex: Int, code: String): String =
        call("submit_2fa", methodIndex, code)

    override suspend fun exportBeacons(devicePasscode: String, escrowRecordId: String?): String =
        call("export_beacons", devicePasscode, escrowRecordId)

    override suspend fun resetSession(): String = call("reset_session")

    /**
     * `dsid` + `searchPartyToken` + export state - **for encryption only**.
     *
     * The return value contains real credentials and must never be logged or displayed.
     */
    suspend fun accountSnapshot(): String = call("account_snapshot")

    /**
     * Refreshes `searchPartyToken` without password or 2FA — only works while the session
     * is still alive in this app run. The return value contains real credentials: store it,
     * do not display it.
     */
    suspend fun refreshTokens(): String = call("refresh_tokens")
}

/**
 * The dummy headers that previously lived here.
 *
 * Intentionally removed rather than renamed: since `FindMyPython.ensureStarted` centrally
 * registers `MacAdiAnisetteHeaders`, there must not be a second silent placeholder that
 * could accidentally become active again. Tests that need fixed headers should pass them
 * explicitly to [PythonFindMyCloudImporter].
 */
