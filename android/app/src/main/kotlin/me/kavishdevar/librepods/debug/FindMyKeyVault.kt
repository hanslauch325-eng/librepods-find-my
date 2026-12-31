/*
    LibrePods - AirPods liberated from Apple’s ecosystem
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

package me.kavishdevar.librepods.debug

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Beacon keys stored encrypted on the device.
 *
 * <p><b>Why store them at all.</b> Signing in to iCloud is the expensive and delicate part
 * (Anisette machine, second factor, device passcode). The keys derived from it are just
 * plain data — and without storing them, every launch would have to repeat the entire flow.
 *
 * <p><b>How.</b> AES-256/GCM with a key that never leaves the process: it lives in the
 * Android Keystore, is generated on first save, and is neither exportable nor included in
 * backups. The file contains only `Version ‖ IV ‖ Ciphertext+Tag`.
 *
 * <p><b>Where.</b> `filesDir/findmy/secrets/` — intentionally outside `noBackupFilesDir`,
 * so the backup rules can explicitly name the path they exclude (a `noBackupFilesDir` would
 * not be backed up either, but that intent would be invisible).
 *
 * <p><b>What is not stored here.</b> No password, no 2FA code, no device passcode, and no
 * `searchPartyToken`. The vault holds only what `FindMyKeyImport` parses.
 */
class FindMyKeyVault(
    context: Context,
    relativePath: String = RELATIVE_PATH,
    private val keyAlias: String = KEY_ALIAS
) {

    private val appContext = context.applicationContext
    private val file = File(appContext.filesDir, relativePath)

    /** Writes [payload] encrypted, replacing any existing vault file. */
    fun save(payload: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))

        val target = file
        target.parentFile?.mkdirs()
        val partial = File(target.parentFile, target.name + ".partial")
        partial.writeBytes(byteArrayOf(VERSION) + iv + encrypted)
        if (!partial.renameTo(target)) {
            target.delete()
            if (!partial.renameTo(target)) {
                throw IllegalStateException("could not write $target")
            }
        }
    }

    /** Reads the vault, or returns `null` if none exists. */
    fun load(): String? {
        if (!file.isFile) return null
        return try {
            val bytes = file.readBytes()
            if (bytes.size <= 1 + IV_BYTES || bytes[0] != VERSION) {
                Log.w(TAG, "the vault is not in the expected format")
                return null
            }
            val iv = bytes.copyOfRange(1, 1 + IV_BYTES)
            val encrypted = bytes.copyOfRange(1 + IV_BYTES, bytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (e: Exception) {
            // A missing Keystore key (factory reset, new device) makes the file
            // unreadable - this is an expected state and no reason to crash.
            Log.w(TAG, "could not read the vault", e)
            null
        }
    }

    /** Deletes the vault file and its associated key. */
    fun clear() {
        file.delete()
        try {
            val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (store.containsAlias(keyAlias)) store.deleteEntry(keyAlias)
        } catch (e: Exception) {
            Log.w(TAG, "could not delete the vault key", e)
        }
    }

    /** Whether a vault file exists (without decrypting it). */
    fun exists(): Boolean = file.isFile

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // Do not require user authentication: the keys are needed in the background, and
                // a prompt on startup would make "Find My" unusable.
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val TAG = "FindMyKeyVault"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "librepods-findmy-beacons"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val IV_BYTES = 12
        private const val VERSION = 1.toByte()

        /** Must match the exclusion in the backup rules. */
        const val RELATIVE_PATH = "findmy/secrets/beacons.enc"

        /** Account snapshot: `dsid`, `searchPartyToken`, and export state. */
        const val ACCOUNT_PATH = "findmy/secrets/account.enc"

        /** Vault for the account - separate key, separate file. */
        fun forAccount(context: Context): FindMyKeyVault =
            FindMyKeyVault(context, ACCOUNT_PATH, "librepods-findmy-account")

        /** Most recently fetched location, persisted across restarts. */
        const val LOCATION_PATH = "findmy/secrets/location.enc"

        fun forLocation(context: Context): FindMyKeyVault =
            FindMyKeyVault(context, LOCATION_PATH, "librepods-findmy-location")
    }
}
