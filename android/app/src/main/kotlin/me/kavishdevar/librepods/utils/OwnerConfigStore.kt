package me.kavishdevar.librepods.utils

import android.util.Base64
import java.io.File

/** Runtime-only bridge between the app and the Bluetooth UID (1002).
 *
 * LTK values are accepted and preserved here, but are never logged. The app writes the
 * complete file through `su` using a same-directory temporary file and an atomic rename.
 */
object OwnerConfigStore {
    const val PATH = "/data/misc/bluetooth/librepods_owner.conf"

    data class Config(val values: Map<String, String>) {
        val enabled: Boolean get() = values["enabled"] == "1"
        val publicMac: String? get() = values["public_mac"]?.takeIf(::isMac)
        val randomMac: String? get() = values["random_mac"]?.takeIf(::isMac)
    }

    fun read(): Config? {
        val file = File(PATH)
        if (!file.isFile) return null
        val values = linkedMapOf<String, String>()
        runCatching {
            file.forEachLine { line ->
                val separator = line.indexOf('=')
                if (separator > 0) {
                    values[line.substring(0, separator).trim()] = line.substring(separator + 1).trim()
                }
            }
        }.getOrNull() ?: return null
        if (values["enabled"] != "1") return null
        if (values["public_mac"]?.let(::isMac) != true) return null
        values["random_mac"]?.let { if (!isMac(it)) values.remove("random_mac") }
        return Config(values)
    }

    fun updateRandomMac(mac: String): Boolean {
        val normalized = normalizeMac(mac) ?: return false
        // The file is intentionally 0600 and owned by Bluetooth (UID 1002), so the
        // application UID cannot read it directly. Read it through su before updating
        // random_mac; otherwise random_ltk would be dropped on every scan.
        val values = (read()?.values ?: readRoot()?.values)?.toMutableMap()
            ?: linkedMapOf(
                "enabled" to "1",
                "public_mac" to "78:79:84:2C:FD:25",
                "public_rev_ltk" to "0",
                "random_rev_ltk" to "0"
            )
        values["enabled"] = "1"
        values["random_mac"] = normalized
        return writeRoot(values)
    }

    private fun readRoot(): Config? {
        return runCatching {
            val process = ProcessBuilder("su", "-c", "cat '$PATH'")
                .redirectErrorStream(true)
                .start()
            val text = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (process.waitFor() != 0) return@runCatching null
            val values = text.lineSequence()
                .mapNotNull { line ->
                    val separator = line.indexOf('=')
                    if (separator <= 0) null
                    else line.substring(0, separator).trim() to line.substring(separator + 1).trim()
                }
                .toMap(linkedMapOf())
            if (values["enabled"] != "1" || values["public_mac"]?.let(::isMac) != true) {
                null
            } else {
                Config(values)
            }
        }.getOrNull()
    }

    private fun writeRoot(values: Map<String, String>): Boolean {
        val body = values.toSortedMap().entries.joinToString("\n", postfix = "\n") { "${it.key}=${it.value}" }
        val encoded = Base64.encodeToString(body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val command = """
            set -eu
            target='$PATH'
            tmp="$PATH.tmp.${'$'}${'$'}"
            printf '%s' '$encoded' | base64 -d > "${'$'}tmp"
            chown 1002:1002 "${'$'}tmp"
            chmod 0600 "${'$'}tmp"
            mv -f "${'$'}tmp" "${'$'}target"
        """.trimIndent()
        return runCatching {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            process.inputStream.close()
            process.waitFor() == 0
        }.getOrDefault(false)
    }

    private fun normalizeMac(value: String): String? {
        val clean = value.replace(":", "").replace("-", "").trim()
        if (clean.length != 12 || clean.any { it.digitToIntOrNull(16) == null }) return null
        return clean.chunked(2).joinToString(":") { it.uppercase() }
    }

    private fun isMac(value: String): Boolean = normalizeMac(value) != null
}
