package me.kavishdevar.librepods.audio.virtualmic

/**
 * One-way signal from a hooked app process (inside WhatsApp, Telegram, ...) back to the
 * LibrePodsService: "a supported AudioRecord just started/stopped". This is what gates the
 * whole feature: nothing touches HFP or the AACP microphone stream unless some scoped app
 * is actually, right now, recording through a matching AudioRecord.
 *
 * A normal cellular call is unaffected by construction: the dialer/Telecom stack is never in
 * scope.list and carries call audio through the modem/HAL, not through a Java AudioRecord, so
 * it never sends this broadcast. An app the user did not enable in the Xposed/LSPosed module
 * scope never gets this hook installed at all and falls back to the plain Android microphone.
 *
 * Plain explicit broadcast: cheap, needs no permission beyond the two apps existing, and keeps
 * working even though the module/host app and the hooked app are different processes and UIDs.
 */
object VirtualMicIpc {
    const val TARGET_PACKAGE = "me.kavishdevar.librepods"
    const val ACTION_DEMAND = "me.kavishdevar.librepods.action.VIRTUAL_MIC_DEMAND"
    const val EXTRA_ACTIVE = "active"
    const val EXTRA_PACKAGE = "package"
}
