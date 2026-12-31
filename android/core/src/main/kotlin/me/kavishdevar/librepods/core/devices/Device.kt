package me.kavishdevar.librepods.core.devices

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Context.RECEIVER_EXPORTED
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.createBluetoothSocket
import kotlin.time.Duration.Companion.milliseconds

sealed interface Device<S: DeviceState, T: DeviceSettings, M: DeviceMetadata> {
    private val TAG: String
        get() = "LibrePodsDevice<${macAddress.toRedactedString()}>"

    // todo: somehow remove context from here. maybe get Profile from service?
    val context: Context

    val macAddress: MacAddress

    val bluetoothAdapter: BluetoothAdapter
    val bluetoothDevice: BluetoothDevice

    val connectionState: StateFlow<ConnectionState>

    val state: StateFlow<S>
    val settings: StateFlow<T>
    val metadata: StateFlow<M>

    val connectionNumber: StateFlow<Int>

    fun connect(): Boolean

    fun disconnect()

    fun createSocket(uuid: ParcelUuid, psm: Int) = createBluetoothSocket(
        adapter = bluetoothAdapter,
        device = bluetoothDevice,
        uuid = uuid,
        psm = psm
    )

    fun disableAudio() {
        disableA2dp()
        disableHeadset()
    }

    fun disableA2dp() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        if (context.checkSelfPermission("android.permission.BLUETOOTH_PRIVILEGED") == PackageManager.PERMISSION_GRANTED) {
            bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        try {
                            if (proxy.getConnectionState(bluetoothDevice) == BluetoothProfile.STATE_DISCONNECTED) {
                                Log.d(TAG, "Already disconnected from A2DP")
                                return
                            }
                            val method = proxy.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.java)
                            Log.d(TAG, "calling A2DP.setConnectionPolicy(0)")
                            method.invoke(proxy, bluetoothDevice, 0)
                        } catch (e: Exception) {
                            e.printStackTrace()
                        } finally {
                            bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                        }
                    }
                }

                override fun onServiceDisconnected(profile: Int) {}
            }, BluetoothProfile.A2DP)
        } else {
            Log.d(TAG, "not disconnecting A2DP, no BLUETOOTH_PRIVILEGED permission")
        }
    }

    fun disableHeadset() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        val method = proxy.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.java)
                        Log.d(TAG, "calling HEADSET.setConnectionPolicy(0)")
                        method.invoke(proxy, bluetoothDevice, 0)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }
            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.HEADSET)
    }

    fun enableAudio() {
        enableA2dp()
        enableHeadset()
    }

    fun enableA2dp() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.A2DP) {
                    try {
                        val policyMethod = proxy.javaClass.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.javaPrimitiveType ?: Int::class.java)
                        policyMethod.invoke(proxy, bluetoothDevice, 100)
                    } catch (_: Exception) {}

                    try {
                        if (proxy.getConnectionState(bluetoothDevice) != BluetoothProfile.STATE_CONNECTED) {
                            val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                            connectMethod.invoke(proxy, bluetoothDevice)
                        }
                    } catch (_: Exception) {}
                    finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
    }

    fun enableHeadset() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        val policyMethod = proxy.javaClass.getMethod(
                            "setConnectionPolicy",
                            BluetoothDevice::class.java,
                            Int::class.javaPrimitiveType ?: Int::class.java
                        )
                        policyMethod.invoke(proxy, bluetoothDevice, 100)
                    } catch (_: Exception) {}

                    try {
                        if (proxy.getConnectionState(bluetoothDevice) != BluetoothProfile.STATE_CONNECTED) {
                            val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                            connectMethod.invoke(proxy, bluetoothDevice)
                        }
                    } catch (_: Exception) {}
                    finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.HEADSET)
    }

    fun connectAudio() {
        connectA2dp()
        connectHeadset()
    }

    fun connectA2dp() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.A2DP) {
                    try {
                        if (proxy.getConnectionState(bluetoothDevice) != BluetoothProfile.STATE_CONNECTED) {
                            val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                            connectMethod.invoke(proxy, bluetoothDevice)
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
    }

    fun connectHeadset() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        if (proxy.getConnectionState(bluetoothDevice) != BluetoothProfile.STATE_CONNECTED) {
                            val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                            connectMethod.invoke(proxy, bluetoothDevice)
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.HEADSET)
    }

    fun disconnectAudio() {
        disconnectA2dp()
        disconnectHeadset()
    }

    fun disconnectA2dp() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.A2DP) {
                    try {
                        val disconnectMethod = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                        disconnectMethod.invoke(proxy, bluetoothDevice)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
    }

    fun disconnectHeadset() {
        val bluetoothAdapter = context.getSystemService(BluetoothManager::class.java).adapter

        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HEADSET) {
                    try {
                        val disconnectMethod = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                        disconnectMethod.invoke(proxy, bluetoothDevice)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.HEADSET)
    }

    fun waitForA2dpConnection(
        context: Context,
        onConnected: () -> Unit
    ): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val state = intent.getIntExtra(
                    BluetoothProfile.EXTRA_STATE,
                    BluetoothProfile.STATE_DISCONNECTED
                )
                val previousState = intent.getIntExtra(
                    BluetoothProfile.EXTRA_PREVIOUS_STATE,
                    BluetoothProfile.STATE_DISCONNECTED
                )
                val device = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java
                )

                if (
                    state == BluetoothProfile.STATE_CONNECTED &&
                    previousState != BluetoothProfile.STATE_CONNECTED &&
                    device?.address == macAddress.value
                ) {
                    context.unregisterReceiver(this)
                    onConnected()
                }
            }
        }

        context.registerReceiver(
            receiver,
            IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED),
            RECEIVER_EXPORTED
        )

        return receiver
    }

    private fun isPhoneCallActive(): Boolean {
        return try {
            val telephonyManager = context.getSystemService(android.telephony.TelephonyManager::class.java)
            val callState = telephonyManager?.callState ?: android.telephony.TelephonyManager.CALL_STATE_IDLE
            (callState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK) ||
            (callState == android.telephony.TelephonyManager.CALL_STATE_RINGING)
        } catch (_: Exception) {
            false
        }
    }

    fun reconnectA2dp() {
        bluetoothAdapter.getProfileProxy(
            context,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(
                    profile: Int,
                    proxy: BluetoothProfile
                ) {
                    if (profile != BluetoothProfile.A2DP) return

                    val a2dp = proxy as BluetoothA2dp

                    try {
                        val connectMethod = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                        val disconnectMethod = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)

                        Log.i(TAG, "reconnectA2dp: disconnecting A2DP for ${bluetoothDevice.address}")
                        disconnectMethod.invoke(proxy, bluetoothDevice)

                        CoroutineScope(Dispatchers.IO).launch {
                            delay(1000.milliseconds)

                            Log.i(TAG, "reconnectA2dp: reconnecting A2DP for ${bluetoothDevice.address}")
                            connectMethod.invoke(proxy, bluetoothDevice)

                            delay(3000.milliseconds)
                            bluetoothAdapter.closeProfileProxy(
                                BluetoothProfile.A2DP,
                                a2dp
                            )
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to reconnect A2DP", e)
                        try {
                            bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp)
                        } catch (_: Exception) {}
                    }
                }

                override fun onServiceDisconnected(profile: Int) {}
            },
            BluetoothProfile.A2DP
        )
    }

    /**
     * Queries the current A2DP connection and playing state (`connected to playing`).
     * Returns `null` if the profile proxy cannot be obtained within [timeoutMs].
     */
    suspend fun queryA2dpState(timeoutMs: Long = 1_500L): Pair<Boolean, Boolean>? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                var settled = false
                val listener = object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (profile != BluetoothProfile.A2DP) return
                        val result = try {
                            val a2dp = proxy as BluetoothA2dp
                            val connected = a2dp.getConnectionState(bluetoothDevice) == BluetoothProfile.STATE_CONNECTED
                            val playing = connected && a2dp.isA2dpPlaying(bluetoothDevice)
                            connected to playing
                        } catch (e: Exception) {
                            Log.w(TAG, "queryA2dpState failed", e)
                            null
                        } finally {
                            runCatching { bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy) }
                        }
                        if (!settled && cont.isActive) {
                            settled = true
                            cont.resume(result)
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {}
                }
                val ok = runCatching {
                    bluetoothAdapter.getProfileProxy(context, listener, BluetoothProfile.A2DP)
                }.getOrDefault(false)
                if (!ok && !settled && cont.isActive) {
                    settled = true
                    cont.resume(null)
                }
            }
        }

    /**
     * Diagnostics: logs whether A2DP stays connected / playing, e.g. while the AACP microphone
     * stream is active. Look for "A2DP [" in logcat.
     */
    fun logA2dpState(reason: String) {
        bluetoothAdapter.getProfileProxy(
            context,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile != BluetoothProfile.A2DP) return

                    try {
                        val a2dp = proxy as BluetoothA2dp
                        Log.i(
                            TAG,
                            "A2DP [$reason]: connectionState=${a2dp.getConnectionState(bluetoothDevice)} " +
                                "playing=${a2dp.isA2dpPlaying(bluetoothDevice)}"
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to read A2DP state", e)
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }

                override fun onServiceDisconnected(profile: Int) {}
            },
            BluetoothProfile.A2DP
        )
    }

    /**
     * Unlike [reconnectA2dp] this does nothing if A2DP is still connected, so it does not
     * interrupt playback unnecessarily.
     */
    fun reconnectA2dpIfDown() {
        bluetoothAdapter.getProfileProxy(
            context,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile != BluetoothProfile.A2DP) return

                    try {
                        val a2dp = proxy as BluetoothA2dp
                        if (a2dp.getConnectionState(bluetoothDevice) == BluetoothProfile.STATE_CONNECTED) {
                            Log.i(TAG, "A2DP still connected, not reconnecting")
                        } else {
                            Log.i(TAG, "A2DP is down, reconnecting")
                            proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                                .invoke(proxy, bluetoothDevice)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to check/reconnect A2DP", e)
                    } finally {
                        bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                    }
                }

                override fun onServiceDisconnected(profile: Int) {}
            },
            BluetoothProfile.A2DP
        )
    }

    fun setHfpEnabled(enabled: Boolean) {
        bluetoothAdapter.getProfileProxy(
            context,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(
                    profile: Int,
                    proxy: BluetoothProfile
                ) {
                    if (profile != BluetoothProfile.HEADSET) return

                    try {
                        val setPolicyMethod = proxy.javaClass.getMethod(
                            "setConnectionPolicy",
                            BluetoothDevice::class.java,
                            Int::class.javaPrimitiveType
                        )
                        val policy = if (enabled) 100 else 0
                        setPolicyMethod.invoke(proxy, bluetoothDevice, policy)
                        Log.i(TAG, "HFP profile connection policy set to $policy for ${bluetoothDevice.address}")
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to set HFP connection policy", e)
                    } finally {
                        bluetoothAdapter.closeProfileProxy(
                            BluetoothProfile.HEADSET,
                            proxy
                        )
                    }
                }

                override fun onServiceDisconnected(profile: Int) {}
            },
            BluetoothProfile.HEADSET
        )
    }
}

interface DeviceState
interface DeviceSettings
interface DeviceMetadata {
    val name: String
    val iconName: String
}
