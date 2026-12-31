// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import org.json.JSONObject

internal const val PREFS = "librepods_coloros"
internal const val COLOROS_ENABLED = "coloros_enabled"
internal const val SETTINGS_SAVED_TOAST_ENABLED = "settings_saved_toast_enabled"
internal const val REQUEST = "mock_request"
internal const val LIVE_STATE = "live_state"
internal const val POPUP_REQUEST = "popup_request"
/** Timestamp written by the ColorOS hook only after it actually accepted the launch. */
internal const val POPUP_LAUNCH_ACK = "popup_launch_ack"
internal const val COMMAND = "command"
internal const val ACTION_COLOROS_CONTROL = "me.kavishdevar.librepods.COLOROS_CONTROL"
internal const val TTL = 60_000L

internal data class ColorOsPodsState(
    val deviceName: String,
    val macAddress: String,
    val isConnected: Boolean,
    val leftBattery: Int,
    val rightBattery: Int,
    val caseBattery: Int,
    val leftCharging: Boolean,
    val rightCharging: Boolean,
    val caseCharging: Boolean,
    /** LibrePods control value: 1 off, 2 ANC, 3 transparency, 4 adaptive. */
    val ancMode: Int,
    val inEar: Boolean = false,
    val earDetection: Boolean = true,
    val conversationAwareness: Boolean = false,
    val adaptiveVolume: Boolean = false,
    val loudSoundReduction: Boolean = false,
    val caPauseMusic: Boolean = false,
    val smartRouting: Boolean = false,
    val disconnectNotWearing: Boolean = false,
    val sleepDetection: Boolean = false,
    val optimizedCharging: Boolean = false,
    val caseChargingSounds: Boolean = true,
    val allowOffMode: Boolean = false,
    val modelNumber: String = "",
    val firmwareVersion: String = "",
    val micMode: Int = 0,
    val callFlipped: Boolean = false,
    val pressSpeed: Int = 0,
    val holdDuration: Int = 0,
    val oneBudAnc: Boolean = false,
    val chimeVolume: Int = 80,
    val volumeSwipe: Boolean = true,
    val swipeInterval: Int = 1,
    val ppeEnabled: Boolean = false,
    val leftLongPress: Int = 0,
    val rightLongPress: Int = 0,
    val cycleMask: Int = 0x0E,
    val eqEnabled: Boolean = false,
    val eqLow: Int = 50,
    val eqMid: Int = 50,
    val eqHigh: Int = 50,
    val hearingAidEnabled: Boolean = false,
    val headGesturesEnabled: Boolean = false,
    val headGesturesOffset: Int = 28,
    val heartRateBpm: Int = 0,
    val isRecording: Boolean = false,
    val trEnabled: Boolean = false,
    val trAmp: Int = 50,
    val trBal: Int = 0,
    val trTone: Int = 0,
    val trAnr: Int = 0,
    val trBoost: Boolean = false,
    val findMyLocation: String = "",
    val findMyCoords: String = "",
    val hrmAutoStart: Boolean = false,
    val adaptiveStrength: Int = 50,
    val highQualityTwoWay: Boolean = false,
    val flipPitchRoll: Boolean = false,
    val appleRecenter: Boolean = false,
    val recordingsList: String = "",
    val findMySignedIn: Boolean = false,
    val findMyAutoSync: Boolean = false,
    val findMyAutoInfo: String = "",
    val findMyItemsJson: String = "",
    val leftBehindEnabled: Boolean = false,
    val leftBehindRadiusMeters: Int = 135,
    val leftBehindStatus: String = "",
    val leftBehindSafeZonesJson: String = "",
    val capsuleTriggerTime: Long = 0L,
    val capsuleIconUri: String = "",
    val cameraAction: Int = 0
) {
    fun batteries() = intArrayOf(
        leftBattery, rightBattery, caseBattery,
        charge(leftBattery, leftCharging), charge(rightBattery, rightCharging),
        charge(caseBattery, caseCharging)
    )

    private fun charge(level: Int, charging: Boolean) = when {
        level < 0 -> 4
        charging -> 1
        else -> 2
    }

    /** ColorOS feature value: 1 off, 2 ANC, 3 transparency, 4 adaptive. */
    val colorOsNoiseMode get() = when (ancMode) {
        2 -> 2
        3 -> 3
        4 -> 4
        else -> 1
    }

    fun encode(time: Long) = JSONObject()
        .put("time", time).put("name", deviceName).put("mac", macAddress)
        .put("connected", isConnected).put("battery", org.json.JSONArray(batteries()))
        .put("mode", ancMode).put("inEar", inEar)
        .put("ear", earDetection).put("ca", conversationAwareness)
        .put("adaptiveVol", adaptiveVolume)
        .put("loudSound", loudSoundReduction)
        .put("caPause", caPauseMusic)
        .put("smartRouting", smartRouting)
        .put("disconnectNotWearing", disconnectNotWearing)
        .put("sleepDetect", sleepDetection)
        .put("optCharging", optimizedCharging)
        .put("caseSounds", caseChargingSounds)
        .put("allowOff", allowOffMode)
        .put("modelNumber", modelNumber)
        .put("firmware", firmwareVersion)
        .put("micMode", micMode)
        .put("callFlipped", callFlipped)
        .put("pressSpeed", pressSpeed)
        .put("holdDuration", holdDuration)
        .put("oneBudAnc", oneBudAnc)
        .put("chimeVolume", chimeVolume)
        .put("volumeSwipe", volumeSwipe)
        .put("swipeInterval", swipeInterval)
        .put("ppe", ppeEnabled)
        .put("leftLp", leftLongPress)
        .put("rightLp", rightLongPress)
        .put("cycleMask", cycleMask)
        .put("eqEn", eqEnabled)
        .put("eqLow", eqLow)
        .put("eqMid", eqMid)
        .put("eqHigh", eqHigh)
        .put("haEn", hearingAidEnabled)
        .put("hgEn", headGesturesEnabled)
        .put("hgOff", headGesturesOffset)
        .put("hrBpm", heartRateBpm)
        .put("rec", isRecording)
        .put("trEn", trEnabled)
        .put("trAmp", trAmp)
        .put("trBal", trBal)
        .put("trTone", trTone)
        .put("trAnr", trAnr)
        .put("trBoost", trBoost)
        .put("fmLoc", findMyLocation)
        .put("fmCoords", findMyCoords)
        .put("hrmAuto", hrmAutoStart)
        .put("adpStr", adaptiveStrength)
        .put("hqTwoWay", highQualityTwoWay)
        .put("flipPR", flipPitchRoll)
        .put("appleRecenter", appleRecenter)
        .put("recList", recordingsList)
        .put("fmSignedIn", findMySignedIn)
        .put("fmAuto", findMyAutoSync)
        .put("fmAutoInfo", findMyAutoInfo)
        .put("fmItems", findMyItemsJson)
        .put("lbEn", leftBehindEnabled)
        .put("lbRad", leftBehindRadiusMeters)
        .put("lbStat", leftBehindStatus)
        .put("lbZones", leftBehindSafeZonesJson)
        .put("capsuleTrigger", capsuleTriggerTime)
        .put("capsuleIcon", capsuleIconUri)
        .put("cameraAction", cameraAction)
        .toString()

    companion object {
        fun decode(json: JSONObject): ColorOsPodsState {
            val b = json.getJSONArray("battery")
            return ColorOsPodsState(
                json.getString("name"), json.getString("mac"), json.getBoolean("connected"),
                b.getInt(0), b.getInt(1), b.getInt(2),
                b.getInt(3) == 1, b.getInt(4) == 1, b.getInt(5) == 1,
                json.optInt("mode", 1),
                json.optBoolean("inEar", false),
                json.optBoolean("ear", true),
                json.optBoolean("ca", false),
                json.optBoolean("adaptiveVol", false),
                json.optBoolean("loudSound", false),
                json.optBoolean("caPause", false),
                json.optBoolean("smartRouting", false),
                json.optBoolean("disconnectNotWearing", false),
                json.optBoolean("sleepDetect", false),
                json.optBoolean("optCharging", false),
                json.optBoolean("caseSounds", true),
                json.optBoolean("allowOff", false),
                json.optString("modelNumber", ""),
                json.optString("firmware", ""),
                json.optInt("micMode", 0),
                json.optBoolean("callFlipped", false),
                json.optInt("pressSpeed", 0),
                json.optInt("holdDuration", 0),
                json.optBoolean("oneBudAnc", false),
                json.optInt("chimeVolume", 80),
                json.optBoolean("volumeSwipe", true),
                json.optInt("swipeInterval", 1),
                json.optBoolean("ppe", false),
                json.optInt("leftLp", 0),
                json.optInt("rightLp", 0),
                json.optInt("cycleMask", 0x0E),
                json.optBoolean("eqEn", false),
                json.optInt("eqLow", 50),
                json.optInt("eqMid", 50),
                json.optInt("eqHigh", 50),
                json.optBoolean("haEn", false),
                json.optBoolean("hgEn", false),
                json.optInt("hgOff", 28),
                json.optInt("hrBpm", 0),
                json.optBoolean("rec", false),
                json.optBoolean("trEn", false),
                json.optInt("trAmp", 50),
                json.optInt("trBal", 0),
                json.optInt("trTone", 0),
                json.optInt("trAnr", 0),
                json.optBoolean("trBoost", false),
                json.optString("fmLoc", ""),
                json.optString("fmCoords", ""),
                json.optBoolean("hrmAuto", false),
                json.optInt("adpStr", 50),
                json.optBoolean("hqTwoWay", false),
                json.optBoolean("flipPR", false),
                json.optBoolean("appleRecenter", false),
                json.optString("recList", ""),
                json.optBoolean("fmSignedIn", false),
                json.optBoolean("fmAuto", false),
                json.optString("fmAutoInfo", ""),
                json.optString("fmItems", ""),
                json.optBoolean("lbEn", false),
                json.optInt("lbRad", 135),
                json.optString("lbStat", ""),
                json.optString("lbZones", ""),
                json.optLong("capsuleTrigger", 0L),
                json.optString("capsuleIcon", ""),
                json.optInt("cameraAction", 0)
            )
        }
    }
}

internal data class ColorOsCommand(
    val time: Long,
    val macAddress: String,
    val ancMode: Int,
    val kind: String = "anc"
) {
    fun encode() = JSONObject()
        .put("time", time)
        .put("mac", macAddress)
        .put("mode", ancMode)
        .put("kind", kind)
        .toString()

    companion object {
        fun decode(json: JSONObject) = ColorOsCommand(
            json.getLong("time"),
            json.getString("mac"),
            json.getInt("mode"),
            json.optString("kind", "anc")
        )
    }
}

internal class MockRequest(
    val time: Long,
    val state: ColorOsPodsState,
    val persistent: Boolean
)

// Android 14+ authenticates the originating UID even across hooked system processes.
internal fun android.content.Context.sendColorOsControl(intent: android.content.Intent) {
    if (android.os.Build.VERSION.SDK_INT >= 34) {
        val options = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
        sendBroadcast(intent, null, options.toBundle())
    } else if (packageName == "me.kavishdevar.librepods") {
        sendBroadcast(intent)
    }
}
