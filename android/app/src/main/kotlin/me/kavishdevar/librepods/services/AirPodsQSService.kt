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

@file:OptIn(ExperimentalEncodingApi::class)

package me.kavishdevar.librepods.services

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Quick Settings Tile for AirPods Noise Control (ANC / Adaptive / Transparency / Off).
 * Tapping cycles the active listening mode when connected, or connects the AirPods when disconnected.
 */
class AirPodsQSService : TileService() {

    private var listeningScope: CoroutineScope? = null
    private var deviceObserveJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        Log.d(TAG, "onStartListening")

        listeningScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        listeningScope = scope

        val service = LibrePodsService.instance
        if (service == null) {
            updateTile(device = null, connected = false, ancMode = 0, name = "AirPods")
            return
        }

        scope.launch {
            service.devices.collectLatest { devicesMap ->
                val allApple = devicesMap.values.filterIsInstance<AppleDevice>()
                val target = allApple.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
                    ?: allApple.firstOrNull()

                deviceObserveJob?.cancel()
                if (target == null) {
                    updateTile(device = null, connected = false, ancMode = 0, name = "AirPods")
                    return@collectLatest
                }

                deviceObserveJob = launch {
                    combine(
                        target.connectionState,
                        target.state,
                        target.metadata
                    ) { connState, appleState, metadata ->
                        val connected = connState == ConnectionState.CONNECTED
                        val mode = appleState.controlStates[ControlCommandIdentifier.LISTENING_MODE]
                            ?.getOrNull(0)?.toInt()?.and(0xFF) ?: 2
                        val name = metadata.name.takeIf { it.isNotBlank() } ?: "AirPods"
                        Triple(connected, mode, name)
                    }.collect { (connected, mode, name) ->
                        updateTile(target, connected, mode, name)
                    }
                }
            }
        }
    }

    override fun onStopListening() {
        super.onStopListening()
        Log.d(TAG, "onStopListening")
        deviceObserveJob?.cancel()
        deviceObserveJob = null
        listeningScope?.cancel()
        listeningScope = null
    }

    override fun onClick() {
        super.onClick()
        val service = LibrePodsService.instance
        if (service == null) {
            Log.w(TAG, "onClick ignored: LibrePodsService not running")
            return
        }

        val allApple = service.devices.value.values.filterIsInstance<AppleDevice>()
        val device = allApple.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: allApple.firstOrNull()

        if (device == null) {
            Log.w(TAG, "onClick ignored: no AppleDevice available")
            return
        }

        if (device.connectionState.value != ConnectionState.CONNECTED) {
            Log.i(TAG, "QS tile tapped while disconnected -> connecting ${device.macAddress.toRedactedString()}")
            device.connect()
            return
        }

        val currentMode = device.state.value
            .controlStates[ControlCommandIdentifier.LISTENING_MODE]
            ?.getOrNull(0)?.toInt()?.and(0xFF) ?: 2
        val allowOff = device.state.value
            .controlStates[ControlCommandIdentifier.ALLOW_OFF_OPTION]
            ?.getOrNull(0) == 0x01.toByte()

        val cycleOrder = if (allowOff) listOf(2, 4, 3, 1) else listOf(2, 4, 3)
        val nextIndex = (cycleOrder.indexOf(currentMode) + 1) % cycleOrder.size
        val nextMode = cycleOrder[nextIndex]

        Log.i(TAG, "QS tile cycling ANC mode $currentMode -> $nextMode")
        device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, nextMode)

        val name = device.metadata.value.name.takeIf { it.isNotBlank() } ?: "AirPods"
        updateTile(device, connected = true, ancMode = nextMode, name = name)
    }

    private fun updateTile(
        device: AppleDevice?,
        connected: Boolean,
        ancMode: Int,
        name: String
    ) {
        val tile = qsTile ?: return
        if (connected) {
            tile.state = if (ancMode == 1) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            tile.label = getModeLabel(ancMode)
            tile.subtitle = name
            tile.icon = Icon.createWithResource(this, getModeIcon(ancMode))
        } else if (device != null) {
            tile.state = Tile.STATE_INACTIVE
            tile.label = name
            tile.subtitle = getString(R.string.widget_status_disconnected)
            tile.icon = Icon.createWithResource(this, R.drawable.ic_airpods)
        } else {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.label = getString(R.string.widget_noise_control_label)
            tile.subtitle = getString(R.string.widget_status_disconnected)
            tile.icon = Icon.createWithResource(this, R.drawable.ic_airpods)
        }
        runCatching { tile.updateTile() }
            .onFailure { Log.e(TAG, "Error updating QS tile", it) }
    }

    private fun getModeLabel(mode: Int): String = when (mode) {
        1 -> getString(R.string.off)
        2 -> getString(R.string.noise_cancellation)
        3 -> getString(R.string.transparency)
        4 -> getString(R.string.adaptive)
        else -> getString(R.string.listening_mode)
    }

    private fun getModeIcon(mode: Int): Int = when (mode) {
        1 -> R.drawable.ic_noise_off
        2 -> R.drawable.ic_noise_cancellation
        3 -> R.drawable.ic_transparency
        4 -> R.drawable.ic_adaptive
        else -> R.drawable.ic_airpods
    }

    override fun onTileAdded() {
        super.onTileAdded()
        Log.d(TAG, "Tile added")
    }

    companion object {
        private const val TAG = "AirPodsQSService"
    }
}
