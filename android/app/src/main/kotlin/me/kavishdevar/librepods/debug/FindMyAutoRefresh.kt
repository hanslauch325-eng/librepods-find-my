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
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Der Standort-Abruf im Hintergrund.
 *
 * <p><b>WorkManager, nicht AlarmManager.</b> Der Abruf ist eine kleine HTTPS-Anfrage, die
 * auch nachgeholt werden darf: WorkManager schiebt sie durch Doze, wiederholt sie nach einem
 * Verbindungsabbruch und ueberlebt einen App-Neustart. Ein Wecker wuerde dagegen genau dann
 * feuern, wenn das Geraet im Tiefschlaf ist.
 *
 * <p><b>Alle 15 Minuten ist das Minimum</b>, das WorkManager fuer periodische Arbeit zulaesst -
 * und fuer diesen Zweck ausreichend: eine Sichtung entsteht erst, wenn ein fremdes Geraet
 * vorbeikommt, und die Punkte bleiben in der Ablage stehen.
 *
 * <p><b>Was hier nicht passiert:</b> Der Worker holt keinen Token und meldet sich nicht an.
 * Liegen keine Konto- und Schluesselablagen vor, endet er sofort - ohne Netzverkehr.
 */
object FindMyAutoRefresh {

    /** WorkManager verlangt mindestens 15 Minuten. */
    private const val INTERVAL_MINUTES = 15L
    private const val WORK_NAME = "librepods-findmy-refresh"

    private const val PREFS = "findmy_auto_refresh"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_RUN = "last_run"
    private const val KEY_LAST_RESULT = "last_result"

    private val STAMP = SimpleDateFormat("dd.MM. HH:mm", Locale.US)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    /** Schaltet die Automatik ein oder aus und plant bzw. entfernt die Arbeit. */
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

        // UPDATE: eine Intervall-Aenderung soll die bestehende Arbeit ersetzen, nicht eine
        // zweite anlegen - sonst laufen nach ein paar Umschaltungen mehrere Abrufe parallel.
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    /** Stops background refresh and removes saved run metadata during iCloud sign-out. */
    fun clearForSignOut(context: Context) {
        cancel(context)
        prefs(context).edit().clear().apply()
    }

    /** Haelt fest, was der letzte Hintergrundlauf ergeben hat - fuer die Anzeige. */
    fun recordRun(context: Context, result: String) {
        prefs(context).edit()
            .putString(KEY_LAST_RUN, STAMP.format(Date(System.currentTimeMillis())))
            .putString(KEY_LAST_RESULT, result)
            .apply()
    }

    /** „14.12. 23:20 · 3 Reports" oder `null`, wenn noch nie gelaufen. */
    fun lastRun(context: Context): String? {
        val prefs = prefs(context)
        val stamp = prefs.getString(KEY_LAST_RUN, null) ?: return null
        val result = prefs.getString(KEY_LAST_RESULT, null).orEmpty()
        return if (result.isBlank()) stamp else "$stamp · $result"
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * Ein Hintergrundlauf: 24-Stunden-Fenster, alle drei Records, Ergebnis in die Ablage.
 */
class FindMyRefreshWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val keys = FindMyKeyVault(context)
        val account = FindMyKeyVault.forAccount(context)
        val locations = FindMyKeyVault.forLocation(context)

        // Ohne Ablagen gibt es nichts abzufragen - und der Worker soll nicht mit einem Fehler
        // neu geplant werden, nur weil der Nutzer den Import noch nicht gemacht hat.
        if (!keys.exists() || !account.exists()) {
            FindMyAutoRefresh.recordRun(context, "keine Ablage")
            return Result.success()
        }

        // Die Anisette-Quelle entsteht erst beim ersten Zugriff; ohne Header antwortet Apple 401.
        val importer = PythonFindMyCloudImporter(context)
        me.kavishdevar.librepods.findmy.FindMyPython.ensureStarted(context)

        var newest = ""
        var reports = 0
        return try {
            CaseLocationFetcher(
                context,
                keys,
                account,
                locations,
                me.kavishdevar.librepods.findmy.FindMyPython.anisette(),
                refreshToken = {
                    val body = importer.refreshTokens()
                    val json = runCatching { org.json.JSONObject(body) }.getOrNull()
                    if (json?.optBoolean("ok") == true && json.optBoolean("hasToken")) {
                        account.save(body)
                        body
                    } else {
                        null
                    }
                }
            ).run(24) { line ->
                if (line.startsWith("neuester:")) newest = line.removePrefix("neuester:").trim()
                if (line.contains("Report(s)")) {
                    reports = Regex("""(\d+) Report\(s\)""")
                        .find(line)?.groupValues?.get(1)?.toIntOrNull() ?: reports
                }
            }
            FindMyAutoRefresh.recordRun(
                context,
                if (newest.isNotEmpty()) newest else "$reports Report(s), nichts Neues"
            )
            Result.success()
        } catch (t: Throwable) {
            // Ein Netzwerk- oder Emulatorfehler ist voruebergehend: WorkManager versucht es
            // mit Backoff erneut, statt die Automatik stillschweigend sterben zu lassen.
            FindMyAutoRefresh.recordRun(context, "Fehler: ${t.javaClass.simpleName}")
            Result.retry()
        }
    }
}
