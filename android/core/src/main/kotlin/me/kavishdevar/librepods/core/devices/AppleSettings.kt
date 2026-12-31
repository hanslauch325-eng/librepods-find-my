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
     * Last configured Loud Sound Reduction setting.
     *
     * This value lives on the AirPods' ATT layer and is not cached there (`AppleCache` does
     * not track it). Without this local copy, the setting reset to "off" after every
     * reconnect and was not re-transmitted.
     */
    val loudSoundReductionEnabled: Boolean = false,

    /** Last configured Transparency customization (Base64), re-applied on connect. */
    val transparencyCustomization: String = "",

    /** Last configured Hearing Aid customization (Base64, 104 B), preserved locally across reconnects. */
    val hearingAidCustomization: String = "",


    val conversationAwarenessVolume: Float = 43f,
    val conversationAwarenessReducedVolume: Float = 20f,

    val hrmAlertEnabled: Boolean = false,

    /** Automatically starts heart-rate measurement as soon as the AirPods connect. */
    val hrmAutoStart: Boolean = false,

    @IntRange(from = 120, to = 200) val hrmAlertThreshold: Int = 150,
): DeviceSettings
