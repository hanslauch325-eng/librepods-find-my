package me.kavishdevar.librepods.xposed.findhub

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

private const val TAG = "FindHubDexResolver"

internal data class FindHubClassMap(
    val devicesRepositoryImpl: String,
    val spotRingRequestRouterImpl: String,
    val locateActionHandler: String,
    val spotDeviceNearbyFragment: String,
    val proximityUiViewModel: String,
    val proximityData: String
) {
    fun isComplete(): Boolean =
        devicesRepositoryImpl.isNotBlank() &&
            spotRingRequestRouterImpl.isNotBlank() &&
            locateActionHandler.isNotBlank() &&
            spotDeviceNearbyFragment.isNotBlank() &&
            proximityUiViewModel.isNotBlank() &&
            proximityData.isNotBlank()
}

/**
 * Update-resistant DEX class resolver for `com.google.android.apps.adm`.
 *
 * Google Find Hub is heavily R8-obfuscated, but Google's Flogger logger keeps original class
 * path literals in `<clinit>` / method bytecode. We scan `classes*.dex` once per app
 * `versionCode`, cache the resolved class names in Find Hub's own SharedPreferences, and
 * automatically re-scan if Google Find Hub updates via Play Store.
 */
internal object FindHubDexResolver {
    private const val CACHE_PREFS = "librepods_findhub_dex_cache"

    private const val MARKER_DEVICES_REPO = "com/google/android/apps/adm/devices/impl/DevicesRepositoryImpl"
    private const val MARKER_RING_ROUTER = "com/google/android/apps/adm/integrations/spot/SpotRingRequestRouterImpl"
    private const val MARKER_LOCATE_HANDLER = "com/google/android/apps/adm/integrations/spot/LocateActionHandler"
    private const val MARKER_NEARBY_FRAG = "com/google/android/apps/adm/integrations/spot/nearby/SpotDeviceNearbyFragment"
    private const val MARKER_PROX_VM = "com/google/android/apps/adm/integrations/spot/nearby/ProximityUiViewModel"
    private const val MARKER_PROX_DATA = "ProximityData{signalStrength="

    private val ALL_MARKERS = setOf(
        MARKER_DEVICES_REPO,
        MARKER_RING_ROUTER,
        MARKER_LOCATE_HANDLER,
        MARKER_NEARBY_FRAG,
        MARKER_PROX_VM,
        MARKER_PROX_DATA
    )

    fun resolve(context: Context, loader: ClassLoader): FindHubClassMap? {
        val appInfo = context.applicationInfo ?: return null
        val versionCode = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        }.getOrDefault(0L)

        val prefs = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        if (prefs.getLong("vc2", -1L) == versionCode && versionCode > 0L) {
            val cached = FindHubClassMap(
                devicesRepositoryImpl = prefs.getString("repo", "") ?: "",
                spotRingRequestRouterImpl = prefs.getString("ring", "") ?: "",
                locateActionHandler = prefs.getString("locate", "") ?: "",
                spotDeviceNearbyFragment = prefs.getString("nearbyFrag", "") ?: "",
                proximityUiViewModel = prefs.getString("proxVm", "") ?: "",
                proximityData = prefs.getString("proxData", "") ?: ""
            )
            if (cached.isComplete()) {
                Log.i(TAG, "Loaded cached Find Hub class map for versionCode=$versionCode: $cached")
                return cached
            }
        }

        val apkPath = appInfo.sourceDir ?: return null
        val t0 = System.currentTimeMillis()
        val candidates = scanApk(apkPath)
        val dt = System.currentTimeMillis() - t0

        fun pick(marker: String, predicate: (Class<*>) -> Boolean): String {
            val list = candidates[marker].orEmpty()
            for (name in list) {
                val cls = runCatching { loader.loadClass(name) }.getOrNull() ?: continue
                if (predicate(cls)) return name
            }
            return list.firstOrNull() ?: ""
        }

        val map = FindHubClassMap(
            devicesRepositoryImpl = pick(MARKER_DEVICES_REPO) { cls ->
                cls.superclass == Any::class.java &&
                    cls.declaredMethods.any { it.parameterCount == 3 && it.parameterTypes[0] == List::class.java }
            },
            spotRingRequestRouterImpl = pick(MARKER_RING_ROUTER) { cls ->
                cls.superclass == Any::class.java &&
                    cls.declaredMethods.any { it.parameterCount == 4 && it.parameterTypes[2] == java.lang.Boolean.TYPE }
            },
            locateActionHandler = pick(MARKER_LOCATE_HANDLER) { cls ->
                cls.superclass == Any::class.java &&
                    cls.declaredMethods.any { it.parameterCount == 4 && it.returnType == Void.TYPE } &&
                    cls.declaredMethods.any { it.parameterCount == 2 && it.parameterTypes[1] == Integer.TYPE && it.returnType == Void.TYPE }
            },
            spotDeviceNearbyFragment = pick(MARKER_NEARBY_FRAG) { cls ->
                cls.declaredMethods.any { it.name == "onCreateView" || it.parameterTypes.any { p -> p.name == "android.view.LayoutInflater" } }
            },
            proximityUiViewModel = pick(MARKER_PROX_VM) { cls ->
                cls.declaredMethods.any { it.parameterCount == 2 && it.returnType == Void.TYPE }
            },
            proximityData = pick(MARKER_PROX_DATA) { cls ->
                cls.superclass == Any::class.java && cls.declaredFields.size >= 8
            }
        )
        Log.i(TAG, "Scanned Find Hub DEX in ${dt}ms (vc=$versionCode): $map")
        if (map.isComplete() && versionCode > 0L) {
            prefs.edit()
                .putLong("vc2", versionCode)
                .putString("repo", map.devicesRepositoryImpl)
                .putString("ring", map.spotRingRequestRouterImpl)
                .putString("locate", map.locateActionHandler)
                .putString("nearbyFrag", map.spotDeviceNearbyFragment)
                .putString("proxVm", map.proximityUiViewModel)
                .putString("proxData", map.proximityData)
                .apply()
        }
        return map.takeIf { it.devicesRepositoryImpl.isNotBlank() }
    }

    private fun scanApk(apkPath: String): Map<String, MutableList<String>> {
        val result = mutableMapOf<String, MutableList<String>>()
        ZipFile(apkPath).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.name.endsWith(".dex")) continue
                val bytes = zip.getInputStream(entry).use { ins ->
                    val bos = ByteArrayOutputStream(entry.size.toInt().coerceAtLeast(65536))
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        bos.write(buf, 0, n)
                    }
                    bos.toByteArray()
                }
                scanDex(bytes, result)
            }
        }
        return result
    }

    private fun scanDex(data: ByteArray, result: MutableMap<String, MutableList<String>>) {
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val strIdsSize = bb.getInt(56)
        val strIdsOff = bb.getInt(60)
        val typeIdsOff = bb.getInt(68)
        val classDefsSize = bb.getInt(96)
        val classDefsOff = bb.getInt(100)

        fun readUleb128(posRef: IntArray): Int {
            var res = 0
            var shift = 0
            var p = posRef[0]
            while (true) {
                val b = data[p++].toInt() and 0xFF
                res = res or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            posRef[0] = p
            return res
        }

        fun readString(idx: Int): String {
            val off = bb.getInt(strIdsOff + idx * 4)
            val pRef = intArrayOf(off)
            readUleb128(pRef)
            val start = pRef[0]
            var end = start
            while (end < data.size && data[end] != 0.toByte()) end++
            return String(data, start, end - start, Charsets.UTF_8)
        }

        val markerIndices = HashMap<Int, String>(8)
        for (i in 0 until strIdsSize) {
            val off = bb.getInt(strIdsOff + i * 4)
            val pRef = intArrayOf(off)
            readUleb128(pRef)
            val start = pRef[0]
            // Fast first-byte filter: 'c' (com/google/...) or 'P' (ProximityData...)
            val first = data[start].toInt() and 0xFF
            if (first != 'c'.code && first != 'P'.code) continue
            var end = start
            while (end < data.size && data[end] != 0.toByte()) end++
            val len = end - start
            if (len < 25 || len > 100) continue
            val s = String(data, start, len, Charsets.UTF_8)
            if (s in ALL_MARKERS) {
                markerIndices[i] = s
            }
        }
        if (markerIndices.isEmpty()) return

        val pRef = IntArray(1)
        for (i in 0 until classDefsSize) {
            val base = classDefsOff + i * 32
            val cIdx = bb.getInt(base)
            val cdataOff = bb.getInt(base + 24)
            if (cdataOff == 0) continue

            pRef[0] = cdataOff
            val sfCnt = readUleb128(pRef)
            val ifCnt = readUleb128(pRef)
            val dmCnt = readUleb128(pRef)
            val vmCnt = readUleb128(pRef)
            repeat(sfCnt + ifCnt) {
                readUleb128(pRef); readUleb128(pRef)
            }

            val matched = mutableSetOf<String>()
            for (cnt in intArrayOf(dmCnt, vmCnt)) {
                repeat(cnt) {
                    readUleb128(pRef) // methodIdxDiff
                    readUleb128(pRef) // accessFlags
                    val codeOff = readUleb128(pRef)
                    if (codeOff == 0) return@repeat
                    val insnsSize = bb.getInt(codeOff + 12)
                    val insnsStart = codeOff + 16
                    var pos = 0
                    while (pos + 1 < insnsSize) {
                        val op = bb.getShort(insnsStart + pos * 2).toInt() and 0xFF
                        if (op == 0x1A) { // const-string
                            val sidx = bb.getShort(insnsStart + (pos + 1) * 2).toInt() and 0xFFFF
                            val m = markerIndices[sidx]
                            if (m != null) {
                                matched.add(m)
                            }
                            pos += 2
                            continue
                        }
                        pos++
                    }
                }
            }

            if (matched.isNotEmpty()) {
                val typeStrIdx = bb.getInt(typeIdsOff + cIdx * 4)
                val desc = readString(typeStrIdx)
                if (desc.startsWith("L") && desc.endsWith(";")) {
                    val javaName = desc.substring(1, desc.length - 1).replace('/', '.')
                    for (m in matched) {
                        result.getOrPut(m) { mutableListOf() }.add(javaName)
                    }
                }
            }
        }
    }
}
