package me.kavishdevar.librepods.core.bluetooth.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.verifyRPA
import me.kavishdevar.librepods.core.data.apple.AccessoryState
import me.kavishdevar.librepods.core.data.apple.DeviceColor
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState
import me.kavishdevar.librepods.core.devices.format
import me.kavishdevar.librepods.core.devices.hasSameState
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@SuppressLint("MissingPermission")
class BLEManager(
    private val context: Context,
    private val scope: CoroutineScope,

    private var scanMode: Int,
    private var reportDelay: Long,

    private val getDevices: () -> Map<MacAddress, Device<*, *, *>>,

    private var irkMap: Map<MacAddress, ByteArray>,
    private var encKeyMap: Map<MacAddress, ByteArray>,
) {
    companion object {
        private const val TAG = "BLEManager"

        /**
         * Abklingzeit zwischen zwei Meldungen derselben ungekoppelten Adresse.
         *
         * 2 s: kurz genug, dass die Karte nach dem Schließen sofort wiederkommt, lang genug
         * gegen Flackern bei 500-ms-Scan-Batches.
         */
        private const val UNPAIRED_EMIT_COOLDOWN_MS = 2_000L

        /**
         * Nach dieser Zeit ohne neues Advertisement gilt der Fund als veraltet.
         *
         * Schließt der Nutzer das Case, senden die AirPods nichts mehr. Ohne diese Grenze
         * bliebe die Proximity-Karte dauerhaft stehen („eingefroren“).
         */
        private const val UNPAIRED_STALE_MS = 8_000L

        /**
         * Mindest-RSSI, damit die Pairing-Karte ausgelöst wird.
         *
         * −30 dBm entspricht grob 5–10 cm Abstand – das Case praktisch am Handy. Ohne diese
         * Schwelle lösten auch fremde AirPods in der Umgebung die Karte aus; die
         * Advertisement wird schließlich von jedem Gerät in Reichweite empfangen.
         *
         * Anhaltspunkte (stark geräteabhängig): −20 ≈ 2 cm, −30 ≈ 10 cm, −40 ≈ 30 cm.
         */
        private const val UNPAIRED_MIN_RSSI = -30

        /** Vom Controller gemeldeter „RSSI nicht verfügbar“-Wert. */
        private const val RSSI_UNAVAILABLE = 127

        /**
         * Nach dieser Zeit ohne Advertisement gilt der Deckel als geschlossen.
         *
         * Beim Zuklappen senden die AirPods in aller Regel kein Abschluss-Paket mehr, sie
         * schlafen sofort ein. Ohne diesen Reset blieb `caseLidOpen` dauerhaft auf `true`
         * stehen; weil Service und UI nur auf den Wechsel `false -> true` reagieren, fehlte
         * beim nächsten Öffnen der Zustandswechsel und die Karte erschien nicht.
         *
         * 3 s: die Advertisements laufen bei offenem Deckel mit ~1–2 Hz (auch während einer
         * bestehenden Classic-Verbindung), es entsteht also keine Lücke, solange der Deckel
         * offen ist. Kurz genug, dass ein schnelles Zu/auf nicht in das alte Zeitfenster
         * des vorherigen Öffnens fällt.
         */
        private const val CASE_LID_STALE_MS = 3_000L

        /** Mindestabstand zwischen zwei Neustarts des Scans durch den Watchdog. */
        private const val SCAN_RESTART_MIN_INTERVAL_MS = 10_000L

        private val caseAdvListeners = java.util.concurrent.CopyOnWriteArraySet<CaseAdvListener>()

        fun addCaseAdvListener(listener: CaseAdvListener) {
            caseAdvListeners.add(listener)
        }

        fun removeCaseAdvListener(listener: CaseAdvListener) {
            caseAdvListeners.remove(listener)
        }
    }

    fun interface CaseAdvListener {
        fun onCaseAdv(macUpper: String, rssi: Int, plaintext: ByteArray)
    }

    /**
     * Ein AirPods-Advertisement, das zu **keinem** bekannten Gerät gehört.
     *
     * Grundlage für die Proximity-Karte beim ersten Pairing: hier gibt es noch keinen
     * `AppleDevice`, weil die Classic-Kopplung fehlt.
     *
     * @param modelId zwei Bytes aus der Proximity-Nutzlast (`mfr[3] << 8 | mfr[4]`).
     *   Liegt **vor** dem verschlüsselten 16-Byte-Block und ist ohne `ENC_KEY` lesbar.
     *   Gemessen: `0x2720` bei AirPods Pro 3.
     * @param pairedFlag `mfr[2]`. `1` = gehört bereits einem Gerät, `0`/andere = ungekoppelt.
     */
    data class UnpairedAirPods(
        val address: String,
        val modelId: Int,
        val pairedFlag: Int,
        val rssi: Int,
        val seenAt: Long
    )

    private val _unpairedAirPods = MutableStateFlow<UnpairedAirPods?>(null)

    /** Zuletzt gesehene **ungekoppelte** AirPods, oder `null` wenn keine in Reichweite. */
    val unpairedAirPods: StateFlow<UnpairedAirPods?> = _unpairedAirPods.asStateFlow()

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        context.getSystemService(BluetoothManager::class.java)?.adapter
    }

    private val rpasByPublicMac = mutableMapOf<MacAddress, MutableSet<MacAddress>>()

    /** Wann zuletzt eine ungekoppelte AirPods je Adresse gemeldet wurde (Abklingzeit). */
    private val unpairedLastEmit = mutableMapOf<MacAddress, Long>()

    /** Signatur (Flag/Modell/Status) je Adresse, um {Ä}nderungen zu erkennen. */
    private val lastUnpairedSignature = mutableMapOf<MacAddress, Int>()

    /** Nur Modus (Flag + Modell) je Adresse – hebt die Abklingzeit auf. */
    private val lastUnpairedMode = mutableMapOf<MacAddress, Int>()
    private val caseAddressByPublicMac = mutableMapOf<MacAddress, MutableSet<MacAddress>>()
    private val rejectedRandomMac = mutableSetOf<MacAddress>()

    private var flushJob: Job? = null

    /** Läuft der Scan gerade? Der Watchdog startet ihn sonst neu. */
    @Volatile
    private var scanRunning = false

    /** `true` zwischen [stop] und dem nächsten [start]. */
    @Volatile
    private var stopped = false

    /** Zeitpunkt des letzten Startversuchs, für die Drosselung des Watchdogs. */
    private var lastScanStartAt = 0L

    private val lastSeenMap = mutableMapOf<MacAddress, Long>()
    private var connectionTimeoutJob: Job? = null

    init {
        startTimeoutChecker()
        startUnpairedStalenessChecker()
        startCaseLidStalenessChecker()
        startScanWatchdog()
    }

    /**
     * Setzt [unpairedAirPods] auf `null`, wenn eine Weile kein Advertisement mehr kam.
     *
     * Damit verschwindet die Proximity-Karte, sobald das Case geschlossen wird – vorher
     * blieb sie unbegrenzt stehen, weil das Ausbleiben von Paketen kein Ereignis war.
     */
    private fun startUnpairedStalenessChecker() {
        scope.launch {
            while (isActive) {
                delay(1.seconds)
                val current = _unpairedAirPods.value ?: continue
                if (SystemClock.elapsedRealtime() - current.seenAt > UNPAIRED_STALE_MS) {
                    Log.i(TAG, "ungekoppelte AirPods nicht mehr in Reichweite – Zustand zurücksetzen")
                    _unpairedAirPods.value = null
                }
            }
        }
    }

    /**
     * Setzt [AppleState.caseLidOpen] zurück, sobald keine Advertisements mehr ankommen.
     *
     * Das ist die Gegenrichtung zum Öffnen: der Deckel-Zustand wird ausschließlich aus den
     * Advertisements abgeleitet, und das Ausbleiben von Paketen war bisher kein Ereignis.
     * Dadurch blieb der zuletzt gesehene Zustand (meist „offen“, weil das Zuklappen kein
     * Paket mehr erzeugt) stehen und der nächste Deckelwechsel wurde nicht erkannt.
     */
    private fun startCaseLidStalenessChecker() {
        scope.launch {
            while (isActive) {
                delay(1.seconds)
                val now = System.currentTimeMillis()

                getDevices().values.forEach { device ->
                    val appleDevice = device as? AppleDevice ?: return@forEach
                    if (!appleDevice.state.value.caseLidOpen) return@forEach

                    val lastSeen = lastSeenMap[appleDevice.macAddress] ?: 0L
                    if (lastSeen == 0L || now - lastSeen <= CASE_LID_STALE_MS) return@forEach

                    Log.i(
                        TAG,
                        "keine Advertisements mehr – Deckel gilt als geschlossen " +
                            "(${appleDevice.macAddress.toRedactedString()})"
                    )
                    appleDevice.updateState { it.copy(caseLidOpen = false) }
                }
            }
        }
    }

    /**
     * Startet den Scan neu, wenn er nicht (mehr) läuft.
     *
     * `startScan()` kann fehlschlagen – Bluetooth war beim Start aus, der Controller hat
     * „too frequently“ geantwortet oder das System hat den Scan im Hintergrund beendet.
     * Bisher wurde das einmalig geloggt und der Scan blieb bis zum nächsten
     * Einstellungswechsel tot; dann erscheint die Proximity-Karte überhaupt nicht mehr.
     */
    private fun startScanWatchdog() {
        scope.launch {
            while (isActive) {
                delay(5.seconds)

                if (scanRunning || stopped) continue
                if (bluetoothAdapter?.isEnabled != true) continue
                if (SystemClock.elapsedRealtime() - lastScanStartAt < SCAN_RESTART_MIN_INTERVAL_MS) {
                    continue
                }

                Log.i(TAG, "BLE-Scan läuft nicht – Neustart")
                start()
            }
        }
    }

    private val timeoutDuration = 5.seconds

    private fun startTimeoutChecker() {
        connectionTimeoutJob = scope.launch {
            while (isActive) {
                delay(timeoutDuration / 2)
                val currentTime = System.currentTimeMillis()

                getDevices().values.forEach { device ->
                    val lastSeen = lastSeenMap[device.macAddress] ?: 0L
                    if (lastSeen > 0 && currentTime - lastSeen > timeoutDuration.inWholeMilliseconds) {
                        when (device) {
                            is AppleDevice -> {
                                if (device.connectionState.value == ConnectionState.AVAILABLE) {
                                    Log.i(
                                        TAG,
                                        "Device ${device.macAddress.toRedactedString()} timed out (no packets received). setting to DISCONNECTED"
                                    )
                                    device.updateConnectionState(ConnectionState.DISCONNECTED)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            processScanResult(result)
        }

        override fun onBatchScanResults(results: List<ScanResult?>?) {
            results?.filterNotNull()?.forEach { processScanResult(it) }
        }
    }

    fun start() {
        stopped = false
        lastScanStartAt = SystemClock.elapsedRealtime()

        val bleScanner = bluetoothAdapter?.bluetoothLeScanner
        if (bleScanner == null) {
            scanRunning = false
            Log.w(TAG, "error starting BLE scanner: not available")
            return
        }

        val scanSettings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(reportDelay)
            .build()

        val budsFilter = ScanFilter.Builder()
            .setManufacturerData(
                0x004C,
                byteArrayOf(0x07, 0x00, 0x01),
                byteArrayOf(0xFF.toByte(), 0x00, 0xFF.toByte())
            )
            .build()

        val chargingCaseFilter = ScanFilter.Builder()
            .setManufacturerData(
                0x004C,
                byteArrayOf(0x07, 0x00, 0x06),
                byteArrayOf(0xFF.toByte(), 0x00, 0xFF.toByte())
            )
            .build()

        // Fängt JEDES Apple-Proximity-Pairing-Advertisement (Typ 0x07) ab – auch das
        // einer noch ungekoppelten AirPods. Die beiden Filter darüber matchen nur
        // `mfr[2] == 0x01` bzw. `0x06`; ein ungekoppeltes Gerät sendet dort einen anderen
        // Wert und würde vom Controller verworfen, bevor der Callback läuft.
        val anyProximityFilter = ScanFilter.Builder()
            .setManufacturerData(
                0x004C,
                byteArrayOf(0x07),
                byteArrayOf(0xFF.toByte())
            )
            .build()

        try {
            bleScanner.startScan(
                listOf(budsFilter, chargingCaseFilter, anyProximityFilter),
                scanSettings,
                scanCallback
            )
            scanRunning = true
            Log.i(TAG, "started BLE scan: mode=${scanMode}, delay=${reportDelay}")
        } catch (e: Exception) {
            scanRunning = false
            if (e.message?.contains("too frequently") == true) {
                scope.launch {
                    delay(5.seconds)
                    start()
                }
            } else {
                Log.e(TAG, "error starting BLE scan", e)
            }
        }

        flushJob = scope.launch {
            while (isActive) {
                delay(reportDelay.milliseconds)
                try {
                    bleScanner.flushPendingScanResults(scanCallback)
                } catch (e: Exception) {
                    Log.e(TAG, "error flushing pending scan results", e)
                }
            }
        }
    }

    fun stop() {
        stopped = true
        scanRunning = false
        flushJob?.cancel()
        connectionTimeoutJob?.cancel()
        val bleScanner = bluetoothAdapter?.bluetoothLeScanner ?: return
        try {
            bleScanner.stopScan(scanCallback)
            Log.i(TAG, "stopped BLE scan")
        } catch (e: Exception) {
            Log.e(TAG, "error stopping BLE scan", e)
        }
    }

    fun updateIrkMap(irkMap: Map<MacAddress, ByteArray>) {
        this.irkMap = irkMap
        rejectedRandomMac.clear()
    }

    fun updateEncKeyMap(encKeyMap: Map<MacAddress, ByteArray>) {
        this.encKeyMap = encKeyMap
        rejectedRandomMac.clear()
    }

    fun updateScanMode(scanMode: Int) {
        stop()
        this.scanMode = scanMode
        start()
    }

    fun updateReportDelay(reportDelay: Long) {
        stop()
        this.reportDelay = reportDelay
        start()
    }

    private fun processScanResult(result: ScanResult) {
        val macAddress = MacAddress(result.device.address)

        if (rejectedRandomMac.contains(macAddress)) return

        val manufacturerData = result.scanRecord?.getManufacturerSpecificData(0x004C)?: return


        if (handleAppleCaseAdvertisement(macAddress, manufacturerData, result.rssi)) {
            return
        }

        val deviceMac = resolveDeviceMac(macAddress)
        if (deviceMac != null) {
            handleResolvedAppleBudsAdvertisement(deviceMac, manufacturerData)

            // Bekannt heisst nicht gekoppelt: nach einem Unpair haelt LibrePods die AirPods
            // im Cache (IRK/ENC_KEY), waehrend Android sie vergessen hat.
            if (!isBonded(deviceMac)) {
                reportUnpairedAirPods(deviceMac, manufacturerData, result.rssi)
            }
            return
        }

        // Kein bekanntes Gerät.
        //
        // Bewusst **ohne** Auswertung von `mfr[2]`: ein in Android entkoppeltes Gerät hält
        // sich selbst oft noch für gekoppelt und sendet dort weiterhin `0x01`. Nur auf das
        // Flag zu filtern hiätte solche AirPods nie erkannt.
        //
        // Statt einer dauerhaften Blocklist gibt es eine Abklingzeit, damit die Karte nach
        // dem Schließen erneut erscheinen kann.
        if (reportUnpairedAirPods(macAddress, manufacturerData, result.rssi)) {
            return
        }

        rejectedRandomMac.add(macAddress)
    }

    /** Ist das Gerät in Android aktuell gekoppelt? */
    private fun isBonded(mac: MacAddress): Boolean = try {
        bluetoothAdapter?.getRemoteDevice(mac.value)?.bondState ==
            android.bluetooth.BluetoothDevice.BOND_BONDED
    } catch (_: Exception) {
        false
    }

    /**
     * Meldet ein Proximity-Advertisement, das zu keinem gekoppelten Gerät gehört.
     *
     * Nur der unverschlüsselte Kopf der Nutzlast wird ausgewertet; der 16-Byte-AES-Block
     * am Ende bleibt unangetastet, weil dafür der `ENC_KEY` aus den AACP-Magic-Keys nötig
     * wäre und der bei einem ungekoppelten Gerät nicht vorliegt.
     *
     * Statt einer dauerhaften Blocklist gibt es eine **Abklingzeit** pro Adresse, damit die
     * Karte nach dem Schließen erneut erscheinen kann.
     *
     * @return `true`, wenn das Advertisement als ungekoppelte AirPods gemeldet wurde.
     */
    private fun reportUnpairedAirPods(mac: MacAddress, data: ByteArray, rssi: Int): Boolean {
        if (data.size < 5) return false
        if ((data[0].toInt() and 0xFF) != 0x07) return false

        val pairedFlag = data[2].toInt() and 0xFF
        // Nur das reine Ladecase-Advertisement ausschließen – das wertet bereits
        // [handleAppleCaseAdvertisement] aus.
        if (pairedFlag == 0x06) return false

        // Reichweite prüfen, **bevor** die Abklingzeit greift: so löst die Karte erst aus,
        // wenn das Gerät wirklich nah ist, und schwache Sichtungen verbrauchen die Sperre
        // nicht. Rückgabe `true` = „schon behandelt“, damit die Adresse nicht in
        // `rejectedRandomMac` landet und beim Nährekommen erneut geprüft wird.
        if (rssi == RSSI_UNAVAILABLE) return true
        if (rssi < UNPAIRED_MIN_RSSI) return true

        // Bereits gekoppelte Geräte nie als Pairing-Kandidat melden – auch wenn die
        // Advertisement über eine RPA kommt und die IRK-Auflösung fehlschlägt.
        if (isBonded(mac)) return true
        // Modell-ID 0 ist kein echtes Gerät.
        val modelId = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
        if (modelId == 0) return false

        // Messhilfe: {Ä}nderung von Adresse, Flag, Modell oder Status protokollieren,
        // damit sichtbar wird, was der Doppeltipp am Advertisement ver{ä}ndert.
        val status = if (data.size > 5) data[5].toInt() and 0xFF else -1
        val signature = (pairedFlag shl 16) or (modelId shl 8) or (status and 0xFF)
        if (lastUnpairedSignature.put(mac, signature) != signature) {
            Log.i(
                TAG,
                "Proximity-Ad geaendert: adr=${mac.value} flag=0x${pairedFlag.toString(16)} " +
                    "model=0x${modelId.toString(16)} status=0x${status.toString(16)}"
            )
        }

        val now = SystemClock.elapsedRealtime()

        // Wechsel des Pairing-Modus muss die Abklingzeit umgehen.
        // Gemessen: `flag` springt fuer ~15 ms von 0x1 auf 0x7 und zurueck. Liegt das
        // innerhalb der Abklingzeit, wird der einzige verwertbare Moment verworfen.
        // Nur Modus und Modell zaehlen – das Statusbyte toggelt dauernd (Deckel-Bit).
        val modeSignature = (pairedFlag shl 8) or modelId
        val modeChanged = lastUnpairedMode.put(mac, modeSignature) != modeSignature

        val last = unpairedLastEmit[mac] ?: 0L
        if (!modeChanged && now - last < UNPAIRED_EMIT_COOLDOWN_MS) return true
        unpairedLastEmit[mac] = now

        val discovery = UnpairedAirPods(
            address = mac.value,
            modelId = modelId,
            pairedFlag = pairedFlag,
            rssi = rssi,
            seenAt = now
        )
        Log.i(
            TAG,
            "ungekoppelte AirPods: modelId=0x${modelId.toString(16)} " +
                "pairedFlag=0x${pairedFlag.toString(16)} rssi=$rssi"
        )
        _unpairedAirPods.value = discovery
        return true
    }

    private fun resolveDeviceMac(bleMac: MacAddress): MacAddress? {
        val devices = getDevices()
        var deviceMac: MacAddress? = devices[bleMac]?.macAddress

        if (deviceMac == null) {
            rpasByPublicMac.forEach { (address, addresses) ->
                if (addresses.contains(bleMac)) deviceMac = address
            }
        }

        if (deviceMac == null) {
            irkMap.forEach { (macAddress, irk) ->
                if (verifyRPA(bleMac.value, irk)) {
                    Log.i(TAG, "new RPA verified for device ${macAddress.toRedactedString()}")
                    deviceMac = macAddress
                    rpasByPublicMac.getOrPut(macAddress) { mutableSetOf() }.add(bleMac)
                }
            }
        }

        if (deviceMac == null) {
            // NICHT in rejectedRandomMac aufnehmen – sonst bekommt ein unbekanntes Gerät
            // (z. B. ungekoppelte AirPods) nur eine einzige Chance, gemeldet zu werden.
        }

        return devices[deviceMac]?.macAddress
    }

    @Suppress("unused", "UnusedVariable")
    private fun handleResolvedAppleBudsAdvertisement(
        publicMac: MacAddress,
        data: ByteArray
    ) {
        lastSeenMap[publicMac] = System.currentTimeMillis()
        val encrypted = data.copyOfRange(data.size - 16, data.size)

        val plaintext = try {
            @SuppressLint("GetInstance")
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKeyMap[publicMac], "AES"))
            cipher.doFinal(encrypted)
        } catch (_: Exception) {
            Log.e(TAG, "error decrypting data for device ${publicMac.toRedactedString()}")
            return
        }

        if (plaintext == null) {
            Log.e(TAG, "decrypted data is null for device ${publicMac.toRedactedString()}")
        }

        val paired = data[2].toInt() == 1
        val modelId = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)

        val status = data[5].toInt() and 0xFF
        val lid = data[8].toInt() and 0xFF
        val color = DeviceColor.fromProximity(data[9])
        val state = AccessoryState.fromProximity(data[10])

        val primaryLeft = ((status shr 5) and 0x01) == 1
        val thisInCase = ((status shr 6) and 0x01) == 1
        val xorFactor = primaryLeft xor thisInCase

        val isLeftInEar = if (xorFactor) (status and 0x08) != 0 else (status and 0x02) != 0
        val isRightInEar = if (xorFactor) (status and 0x02) != 0 else (status and 0x08) != 0

        val isFlipped = !primaryLeft

        val leftByteIndex = if (isFlipped) 2 else 1
        val rightByteIndex = if (isFlipped) 1 else 2

        val batteries = buildSet {
            for ((component, index) in listOf(
                BatteryComponent.CASE to 3,
                BatteryComponent.LEFT to leftByteIndex,
                BatteryComponent.RIGHT to rightByteIndex
            )) {
                val raw = plaintext[index].toInt() and 0xFF
                if (raw == 0xFF) continue
                val charging = raw and 0x80 != 0
                add(
                    Battery(
                        component = component,
                        level = raw and 0x7F,
                        status = if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING,
                        source = BatterySource.BUDS_ADVERT,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
        }

        // Der Deckel-Bit im Advertisement ist die primäre Quelle. Zusätzlich musste früher
        // ein Bauteil „lädt“ melden (caseCanBeOpen) – ist der Case leer oder sind die Buds
        // voll, bleibt das Flag aus und die Karte erschien nicht, obwohl der Deckel offen
        // war. Es genügt, dass mindestens ein Bud nicht im Ohr ist: dann ist der Deckel
        // wirklich offen und die Advertisements kommen aus dem Case.
        val lidBitOpen = ((lid shr 3) and 0x01) == 0
        val lidOpen = lidBitOpen && (!isLeftInEar || !isRightInEar)

        val device = (getDevices()[publicMac] as? AppleDevice)

        if (device != null) {
            val previousState = device.state.value

            val updates = batteries.associateBy { it.component }
            val merged = (previousState.battery.filterNot { it.component in updates } + updates.values).toSet()

            val budInCase = batteries.find { it.component == BatteryComponent.LEFT }?.status != BatteryStatus.CHARGING ||
                    batteries.find { it.component == BatteryComponent.LEFT }?.status != BatteryStatus.OPTIMIZED_CHARGING ||
                    batteries.find { it.component == BatteryComponent.RIGHT }?.status != BatteryStatus.CHARGING ||
                    batteries.find { it.component == BatteryComponent.RIGHT }?.status != BatteryStatus.OPTIMIZED_CHARGING

            device.updateState { state ->
                state.copy(
                    battery = merged
                )
            }

            if (!previousState.battery.hasSameState(merged)) {
                Log.d(
                    TAG,
                    "battery changed for ${device.macAddress.toRedactedString()}: ${device.state.value.battery.format()}"
                )
            }

            if ((previousState.primaryComponent != if (primaryLeft) DeviceComponent.LEFT else DeviceComponent.RIGHT) && !budInCase) {
                device.updateState { state ->
                    state.copy(
                        primaryComponent = if (primaryLeft) DeviceComponent.LEFT else DeviceComponent.RIGHT
                    )
                }
                Log.d(TAG, "primary component changed for ${device.macAddress.toRedactedString()}: ${if (primaryLeft) DeviceComponent.LEFT else DeviceComponent.RIGHT}")
            }

            if (previousState.state != state) {
                device.updateState { appleState ->
                    appleState.copy(
                        state = state
                    )
                }
                Log.d(TAG, "state changed for ${device.macAddress.toRedactedString()}: $state")
            }

            if (previousState.caseLidOpen != lidOpen) {
                device.updateState {
                    it.copy(
                        caseLidOpen = lidOpen
                    )
                }
                Log.d(TAG, "case lid open changed for ${device.macAddress.toRedactedString()}: $lidOpen")
            }

            if (device.metadata.value.color != color) {
                device.updateMetadata {
                    it.copy(
                        color = color
                    )
                }
            }

            if (device.connectionState.value == ConnectionState.DISCONNECTED) {
                device.updateConnectionState(ConnectionState.AVAILABLE)
            }

            if (device.connectionState.value != ConnectionState.CONNECTED) {
                val leftCharging = batteries.any { it.component == BatteryComponent.LEFT && it.status == BatteryStatus.CHARGING }
                val rightCharging = batteries.any { it.component == BatteryComponent.RIGHT && it.status == BatteryStatus.CHARGING }

                device.updateState {
                    it.copy(
                        componentState = setOf(
                            DeviceComponentState(
                                component = DeviceComponent.LEFT,
                                status = if (isLeftInEar) ComponentStatus.IN_EAR else if (leftCharging) ComponentStatus.IN_CASE else ComponentStatus.OUT_OF_EAR
                            ),
                            DeviceComponentState(
                                component = DeviceComponent.RIGHT,
                                status = if (isRightInEar) ComponentStatus.IN_EAR else if (rightCharging) ComponentStatus.IN_CASE else ComponentStatus.OUT_OF_EAR
                            )
                        )
                    )
                }
            }
        } else {
            Log.w(
                TAG,
                "that's weird! (device is not apple but has magic keys?)"
            )
            Log.d(
                TAG,
                "received advertisement from ${publicMac.toRedactedString()}: " +
                    "lidOpen=$lidOpen, state=${if (state == AccessoryState.Unknown) data[10].toHexString() else state}, " +
                    "isLeftInEar=$isLeftInEar, isRightInEar=$isRightInEar" + ", batteries=$batteries"
            )
        }
    }

    private fun handleAppleCaseAdvertisement(caseMac: MacAddress, data: ByteArray, rssi: Int): Boolean {
        var offset = 0
        while (offset + 2 <= data.size) {
            val kind = data[offset].toInt() and 0xFF
            val rawLength = data[offset + 1].toInt() and 0xFF
            val length = rawLength and 0x1F
            val payloadStart = offset + 2
            val payloadEnd = payloadStart + length

            if (payloadEnd > data.size) break

            if (kind == 0x07 && length >= 17 && data[payloadStart] == 0x06.toByte()) {
                val encrypted = data.copyOfRange(payloadStart + 1, payloadStart + 17)

                for ((publicMac, key) in encKeyMap.toMap()) {
                    val plaintext = try {
                        @SuppressLint("GetInstance")
                        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
                        cipher.doFinal(encrypted)
                    } catch (_: Exception) {
                        continue
                    }

                    if (!isValidCasePlaintext(plaintext)) continue

                    if (rssi != RSSI_UNAVAILABLE && caseAdvListeners.isNotEmpty()) {
                        val macUpper = caseMac.value.uppercase(java.util.Locale.US)
                        caseAdvListeners.forEach { listener ->
                            runCatching { listener.onCaseAdv(macUpper, rssi, plaintext) }
                        }
                    }

                    val oldCaseMac = caseAddressByPublicMac[publicMac]?.firstOrNull()
                    if (oldCaseMac != caseMac) {
                        caseAddressByPublicMac[publicMac] = mutableSetOf(caseMac)
                        if (oldCaseMac != null) {
                            caseAddressByPublicMac[publicMac]?.add(oldCaseMac)
                        }
                    }

                    rejectedRandomMac.remove(caseMac)

                    val batteries = buildSet {
                        for ((component, index) in listOf(
                            BatteryComponent.CASE to 3,
                            BatteryComponent.LEFT to 4,
                            BatteryComponent.RIGHT to 5
                        )) {
                            val raw = plaintext[index].toInt() and 0xFF
                            if (raw == 0xFF) continue
                            val charging = raw and 0x80 != 0
                            add(
                                Battery(
                                    component,
                                    raw and 0x7F,
                                    if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING,
                                    BatterySource.CASE_ADVERT,
                                    System.currentTimeMillis()
                                )
                            )
                        }
                    }

                    if (batteries.isNotEmpty()) {
                        val device = (getDevices()[publicMac] as? AppleDevice) ?: continue
                        val previousState = device.state.value

                        val updates = batteries.associateBy { it.component }
                        val merged = (previousState.battery.filterNot { it.component in updates } + updates.values).toSet()

                        device.updateState { state ->
                            state.copy(
                                battery = merged
                            )
                        }

                        if (!previousState.battery.hasSameState(merged)) {
                            Log.d(
                                TAG,
                                "battery changed for ${device.macAddress.toRedactedString()} from case: ${device.state.value.battery.format()}"
                            )
                        }
                    }

                    return true
                }
            }
            offset = payloadEnd
        }
        return false
    }

    private fun isValidCasePlaintext(pt: ByteArray): Boolean {
        if (pt.size != 16) return false
        if (pt[1] != 0x20.toByte() || pt[15] != 0.toByte()) return false
        return (3..5).all { index ->
            val battery = pt[index].toInt() and 0xFF
            battery == 0xFF || (battery and 0x7F) <= 100
        }
    }

    fun getCandidateDevicesForProxConnect(): List<Pair<AppleDevice, AccessoryState>> {
        val now = SystemClock.elapsedRealtime()
        return getDevices().values
            .filterIsInstance<AppleDevice>()
            .mapNotNull { device ->
                val lastSeen = lastSeenMap[device.macAddress] ?: return@mapNotNull null
                val accState = device.state.value.state

                val isFresh = (now - lastSeen) <= timeoutDuration.inWholeMilliseconds
                val isNotConnectedLocally = device.connectionState.value != ConnectionState.CONNECTED &&
                    device.connectionState.value != ConnectionState.CONNECTING
                val hasBudInEar = device.state.value.componentState.any { it.status == ComponentStatus.IN_EAR }

                if (isFresh && isNotConnectedLocally && hasBudInEar) {
                    device to accState
                } else {
                    null
                }
            }
    }
}
