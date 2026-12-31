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
import android.text.format.DateUtils
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.findmy.FindMyPython
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Background location refresh.
 *
 * <p><b>WorkManager, not AlarmManager.</b> Fetching is a small HTTPS request that can safely
 * be deferred: WorkManager handles Doze mode, retries after connectivity drops, and survives
 * app restarts. An alarm, by contrast, would fire right when the device is in deep sleep.
 *
 * <p><b>Every 15 minutes is the minimum</b> WorkManager allows for periodic work — and it is
 * sufficient for this purpose: a sighting only occurs when a nearby device passes by, and
 * fetched points remain stored in the vault.
 *
 * <p><b>What does not happen here:</b> The worker does not acquire a token or sign in. If no
 * account and key vaults exist, it exits immediately without any network traffic.
 */
object FindMyAutoRefresh {

    /** WorkManager requires at least 15 minutes. */
    private const val INTERVAL_MINUTES = 15L
    private const val WORK_NAME = "librepods-findmy-refresh"

    private const val PREFS = "findmy_auto_refresh"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_RUN_AT = "last_run_at"
    private const val KEY_LAST_OUTCOME = "last_outcome"
    private const val TAG = "FindMyAutoRefresh"

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    /** Enables or disables automatic refresh and schedules or cancels the periodic work. */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(context) else cancel(context)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
    }

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<FindMyRefreshWorker>(
            INTERVAL_MINUTES, TimeUnit.MINUTES
        )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()

        // UPDATE: an interval change should replace the existing work rather than enqueue
        // a second one - otherwise toggling a few times would leave multiple fetches running in parallel.
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    /** Forgets the last result, so an old "sign in again" does not outlive a new sign-in. */
    fun clearLastResult(context: Context) {
        prefs(context).edit().remove(KEY_LAST_RUN_AT).remove(KEY_LAST_OUTCOME).apply()
    }

    /** Stops background refresh and removes saved run metadata during iCloud sign-out. */
    fun clearForSignOut(context: Context) {
        cancel(context)
        prefs(context).edit().clear().apply()
    }

    /**
     * Fetches the last 24 hours, stores new sightings and remembers how it went.
     *
     * Shared by the background worker and the manual refresh, so both report the same thing.
     */
    suspend fun refresh(context: Context): FindMyRefreshResult {
        val result = try {
            withContext(Dispatchers.IO) { fetch(context.applicationContext) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Location refresh failed", t)
            FindMyRefreshResult.FAILED
        }
        recordRun(context, result)
        return result
    }

    private suspend fun fetch(context: Context): FindMyRefreshResult {
        val keys = FindMyKeyVault(context)
        val account = FindMyKeyVault.forAccount(context)
        // Nothing to ask for: return before starting Python or using the network.
        if (!keys.exists()) return FindMyRefreshResult.NO_KEYS
        if (!account.exists()) return FindMyRefreshResult.SIGN_IN_REQUIRED

        // The Anisette source is initialized on first access; without its headers Apple returns 401.
        FindMyPython.ensureStarted(context)
        val importer = PythonFindMyCloudImporter(context)
        return CaseLocationFetcher(
            context,
            keys,
            account,
            FindMyKeyVault.forLocation(context),
            FindMyPython.anisette(),
            refreshToken = {
                val body = importer.refreshTokens()
                val json = runCatching { JSONObject(body) }.getOrNull()
                if (json?.optBoolean("ok") == true && json.optBoolean("hasToken")) {
                    account.save(body)
                    body
                } else {
                    null
                }
            }
        ).run(24) { }
    }

    private fun recordRun(context: Context, result: FindMyRefreshResult) {
        prefs(context).edit()
            .putLong(KEY_LAST_RUN_AT, System.currentTimeMillis())
            .putString(KEY_LAST_OUTCOME, result.name)
            .apply()
    }

    /** The result of the last refresh, or `null` if there has not been one yet. */
    fun lastResult(context: Context): FindMyRefreshResult? {
        val name = prefs(context).getString(KEY_LAST_OUTCOME, null)
        return FindMyRefreshResult.entries.firstOrNull { it.name == name }
    }

    /** For example "5 min. ago · Locations updated", or `null` if there has not been a refresh yet. */
    fun lastRun(context: Context): String? {
        val result = lastResult(context) ?: return null
        val now = System.currentTimeMillis()
        val lastRunAt = prefs(context).getLong(KEY_LAST_RUN_AT, 0L)
        val time = if (now - lastRunAt < DateUtils.MINUTE_IN_MILLIS) {
            context.getString(R.string.find_my_just_now)
        } else {
            DateUtils.getRelativeTimeSpanString(
                lastRunAt, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE
            )
        }
        return "$time · ${describe(context, result)}"
    }

    fun describe(context: Context, result: FindMyRefreshResult): String = context.getString(
        when (result) {
            FindMyRefreshResult.UPDATED -> R.string.find_my_refresh_updated
            FindMyRefreshResult.NO_SIGHTINGS -> R.string.find_my_refresh_no_sightings
            FindMyRefreshResult.NO_KEYS -> R.string.find_my_refresh_no_keys
            FindMyRefreshResult.SIGN_IN_REQUIRED -> R.string.find_my_refresh_sign_in
            FindMyRefreshResult.FAILED -> R.string.find_my_refresh_failed
        }
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * Single background run: 24-hour window, all three records, saving results to the vault.
 */
class FindMyRefreshWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result =
        when (FindMyAutoRefresh.refresh(applicationContext)) {
            // A network or emulator error is transient: WorkManager retries with backoff
            // instead of letting automatic refresh silently stop.
            FindMyRefreshResult.FAILED -> Result.retry()
            // Missing keys or an expired session need the user; retrying sooner does not help.
            else -> Result.success()
        }
}
