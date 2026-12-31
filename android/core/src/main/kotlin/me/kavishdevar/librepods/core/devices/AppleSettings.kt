package me.kavishdevar.librepods.core.devices

import androidx.annotation.IntRange
import kotlinx.serialization.Serializable
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.StemPressType
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

@Serializable
data class AppleSettings(
    val disconnectWhenNotWearing: Boolean = true, // disconnect_when_not_wearing

    val earDetectionEnabled: Boolean = true,

    val cacheDisconnectedComponentBattery: Boolean = true,

    val headGesturesEnabled: Boolean = true, // head_gestures_enabled
    val headGesturesVerticalOffset: Int = 30,
    val headGesturesHorizontalOffset: Int = 28,
    val headTrackingInterval: Duration = 40.milliseconds,

    val leftLongPressAction: StemAction = StemAction.CYCLE_listening_mode_MODES, // left_long_press_action
    val rightLongPressAction: StemAction = StemAction.CYCLE_listening_mode_MODES, // right_long_press_action

    val cameraAction: StemPressType? = null,

    val showIslandPopup: Boolean = true, // show_island_popup
    val showBottomSheetPopup: Boolean = true, // show_bottom_sheet_popup

    val alwaysConnectWhenAccessoryDisconnected: Boolean = true,

    val connectOnPhoneWhenAccessoryDisconnected: Boolean = true,
    val connectOnPhoneWhenAccessoryIdle: Boolean = true,
    val connectOnPhoneWhenAccessoryMusic: Boolean = true,

    val connectOnMediaWhenAccessoryDisconnected: Boolean = true,
    val connectOnMediaWhenAccessoryIdle: Boolean = true,
    val connectOnMediaWhenAccessoryMusic: Boolean = false,

    val conversationAwarenessPauseMusicEnabled: Boolean = false, // conversation_awareness_pause_music
    val relativeConversationAwarenessVolumeEnabled: Boolean = true, // relative_conversation_awareness_volu

    /**
     * Zuletzt gesetzte Loud-Sound-Reduction-Einstellung.
     *
     * Der Wert liegt auf der ATT-Ebene der AirPods und wird dort nirgends gecacht
     * (`AppleCache` kennt ihn nicht). Ohne diese Kopie stand die Einstellung nach jedem
     * Reconnect wieder auf „aus“ und wurde nicht erneut übertragen.
     */
    val loudSoundReductionEnabled: Boolean = false,

    /** Zuletzt gesetzte Transparency-Konfiguration (Base64), wird beim Verbinden neu geschrieben. */
    val transparencyCustomization: String = "",

    /** Zuletzt gesetzte Hearing-Aid-Anpassungen (Base64, 104 B), bleiben lokal und über Reconnects erhalten. */
    val hearingAidCustomization: String = "",


    val conversationAwarenessVolume: Float = 43f,
    val conversationAwarenessReducedVolume: Float = 20f,

    val hrmAlertEnabled: Boolean = false,

    /** Startet die Herzfrequenz-Messung automatisch, sobald die AirPods verbunden sind. */
    val hrmAutoStart: Boolean = false,

    @IntRange(from = 120, to = 200) val hrmAlertThreshold: Int = 150,
): DeviceSettings
