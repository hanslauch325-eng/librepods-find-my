/*
    LibrePods - AirPods liberated from Apple's ecosystem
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

package me.kavishdevar.librepods.services

import android.app.Notification
import android.app.PendingIntent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

class LibrePodsNotificationListenerService : NotificationListenerService() {
    companion object {
        private const val TAG = "VoipNotificationListener"

        @Volatile
        var instance: LibrePodsNotificationListenerService? = null
            private set

        @Volatile
        var activeVoipCall: VoipCallInfo? = null
            private set
    }

    data class VoipCallInfo(
        val packageName: String,
        val notificationKey: String,
        val acceptIntent: PendingIntent?,
        val declineIntent: PendingIntent?
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.i(TAG, "NotificationListenerService connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance == this) instance = null
        Log.i(TAG, "NotificationListenerService disconnected")
    }

    private val handledKeys = java.util.Collections.synchronizedSet(HashSet<String>())

    // Debounce for onNotificationRemoved: some apps cancel-and-repost their active-call
    // notification every ~10-20s (timer tick, ICE/network re-check, ...) instead of updating it
    // in place. Treating a removal as "the call really ended" immediately causes a brief false
    // "call ended" signal, which released HFP and triggered an audible, unnecessary reconnect -
    // this is the "drops to low quality for 3-4s every 10-20s" symptom. Waiting a few seconds
    // before actually declaring the call ended, and cancelling that if a notification for the
    // same package reappears in the meantime, absorbs that without delaying real call-end by much.
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingEnd: Runnable? = null
    private var pendingEndPackage: String? = null

    fun markKeyHandled(key: String) {
        handledKeys.add(key)
        Log.i(TAG, "Marked call notification key $key as handled")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sbnNonNull = sbn ?: return
        val notification = sbnNonNull.notification ?: return

        val category = notification.category
        val isCallCategory = category == Notification.CATEGORY_CALL

        // a call notification for the package we currently think is ending (or ended) means
        // that was a cancel+repost blip, not a real end - cancel the pending/just-fired "ended"
        // regardless of the handledKeys check below, which is only about the one-time accept flow
        if (isCallCategory && sbnNonNull.packageName == pendingEndPackage) {
            pendingEnd?.let { mainHandler.removeCallbacks(it) }
            pendingEnd = null
            pendingEndPackage = null
            Log.i(TAG, "Call notification reappeared for ${sbnNonNull.packageName}, cancelling pending call-ended")
        }

        val actions = notification.actions ?: return

        if (handledKeys.contains(sbnNonNull.key)) {
            Log.d(TAG, "Ignoring already handled VoIP notification key: ${sbnNonNull.key}")
            return
        }

        var acceptIntent: PendingIntent? = null
        var declineIntent: PendingIntent? = null
        var hasExplicitAcceptAction = false

        for (action in actions) {
            val title = action.title?.toString()?.lowercase() ?: continue
            if (title.contains("answer") || title.contains("accept") || title.contains("annehmen") || title.contains("antworten")) {
                acceptIntent = action.actionIntent
                hasExplicitAcceptAction = true
            } else if (title.contains("decline") || title.contains("reject") || title.contains("ablehnen") || title.contains("auflegen") || title.contains("end")) {
                declineIntent = action.actionIntent
            }
        }

        val notificationText = (notification.extras?.getCharSequence(Notification.EXTRA_TEXT) ?: "").toString().lowercase()
        val notificationTitle = (notification.extras?.getCharSequence(Notification.EXTRA_TITLE) ?: "").toString().lowercase()

        val isOutgoingCall = notificationText.contains("wählt") || notificationText.contains("calling") ||
                notificationText.contains("anrufe") || notificationTitle.contains("wählt") ||
                notificationTitle.contains("calling") || notificationTitle.contains("anrufe")

        // `fullScreenIntent` is set by the incoming-call screen — a second, language-independent
        // signal that the call is ringing. Some VoIP apps no longer post the accept action under
        // the expected title or translate it differently; previously, head gestures would fail to
        // trigger even though the call was ringing.
        val hasFullScreenCallUi = notification.fullScreenIntent != null

        val isIncomingRingingCall = isCallCategory &&
            (hasExplicitAcceptAction || hasFullScreenCallUi) && !isOutgoingCall

        if (isCallCategory) {
            val info = VoipCallInfo(
                packageName = sbnNonNull.packageName,
                notificationKey = sbnNonNull.key,
                acceptIntent = acceptIntent,
                declineIntent = declineIntent
            )
            activeVoipCall = info

            if (isIncomingRingingCall) {
                Log.i(TAG, "Detected INCOMING VoIP call notification from ${sbnNonNull.packageName}")
                LibrePodsService.triggerVoipCallRinging(info)
            } else {
                Log.i(TAG, "Detected OUTGOING/ACTIVE VoIP call notification from ${sbnNonNull.packageName}")
                LibrePodsService.triggerVoipCallActive(info)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val sbnNonNull = sbn ?: return
        handledKeys.remove(sbnNonNull.key)
        if (activeVoipCall?.notificationKey == sbnNonNull.key) {
            val packageName = sbnNonNull.packageName
            Log.i(TAG, "VoIP call notification removed for $packageName, waiting to see if it's a repost before declaring it ended")

            pendingEnd?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable {
                Log.i(TAG, "No repost arrived for $packageName, call really ended")
                activeVoipCall = null
                pendingEnd = null
                pendingEndPackage = null
                LibrePodsService.triggerVoipCallEnded()
            }
            pendingEnd = runnable
            pendingEndPackage = packageName
            mainHandler.postDelayed(runnable, 4000)
        }
    }
}
