package com.raad.mangatranslator.util

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.concurrent.atomic.AtomicBoolean

object SecurePreferences {
    private const val TAG = "SecurePreferences"
    private const val SECURE_PREFS_NAME = "raad_secure_prefs"
    private const val KEY_GEMINI_API_KEY = "secure_gemini_api_key"

    // Legacy unencrypted preference details for migration
    private const val LEGACY_PREFS_NAME = "raad_translator_prefs"
    private const val LEGACY_KEY_GEMINI = "pref_gemini_key"

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    @Volatile
    private var cachedDecryptedKey: String? = null

    private val isMigrated = AtomicBoolean(false)

    /**
     * Validates that a Gemini API key consists exclusively of printable ASCII characters (33..126).
     */
    fun isValidAsciiApiKey(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val trimmed = raw.trim()
        return trimmed.isNotEmpty() && trimmed.all { it.code in 33..126 }
    }

    /**
     * Pure, unit-testable migration helper operating on any SharedPreferences instances.
     * - Preserves an existing valid encrypted key over a legacy plaintext key.
     * - Validates ASCII format before migrating legacy keys.
     * - Removes legacy plaintext key using synchronous `commit()` only after encrypted state is safe.
     */
    fun performKeyMigration(
        legacyPrefs: SharedPreferences,
        securePrefs: SharedPreferences
    ): String? {
        val rawLegacy = legacyPrefs.getString(LEGACY_KEY_GEMINI, null)?.trim()
        if (rawLegacy.isNullOrEmpty()) {
            return securePrefs.getString(KEY_GEMINI_API_KEY, null)?.trim()?.takeIf { isValidAsciiApiKey(it) }
        }

        val existingEncrypted = securePrefs.getString(KEY_GEMINI_API_KEY, null)?.trim()
        val hasValidExisting = isValidAsciiApiKey(existingEncrypted)

        if (!hasValidExisting && isValidAsciiApiKey(rawLegacy)) {
            if (!securePrefs.edit().putString(KEY_GEMINI_API_KEY, rawLegacy).commit()) {
                return null
            }
        }

        // Remove legacy plaintext copy (whether migrated or discarded as corrupt/superseded)
        if (!legacyPrefs.edit().remove(LEGACY_KEY_GEMINI).commit()) {
            return null
        }

        return if (hasValidExisting) {
            existingEncrypted
        } else if (isValidAsciiApiKey(rawLegacy)) {
            rawLegacy
        } else {
            ""
        }
    }

    @Synchronized
    fun getEncryptedPrefs(context: Context): SharedPreferences? {
        cachedPrefs?.let { return it }

        return try {
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            val prefs = EncryptedSharedPreferences.create(
                context.applicationContext,
                SECURE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            cachedPrefs = prefs
            prefs
        } catch (e: Exception) {
            Log.e(TAG, "Android Keystore / EncryptedSharedPreferences init failed: ${e.message}")
            null
        }
    }

    /**
     * Migrates legacy plaintext key if found, using synchronous commit() confirmation
     * before deleting the plaintext copy. Runs at most once per process lifetime.
     */
    @Synchronized
    fun migrateLegacyKeyIfNeeded(context: Context) {
        if (isMigrated.get()) return

        try {
            val legacyPrefs = context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
            if (!legacyPrefs.contains(LEGACY_KEY_GEMINI)) {
                isMigrated.set(true)
                return
            }
            val securePrefs = getEncryptedPrefs(context) ?: return
            val resolved = performKeyMigration(legacyPrefs, securePrefs) ?: return
            cachedDecryptedKey = resolved
            isMigrated.set(true)
        } catch (e: Exception) {
            Log.e(TAG, "Migration error: ${e.message}")
        }
    }

    @Synchronized
    fun saveGeminiApiKey(context: Context, key: String): Boolean {
        val trimmed = key.trim()
        if (trimmed.isNotEmpty() && !isValidAsciiApiKey(trimmed)) {
            Log.w(TAG, "Refusing to save non-ASCII Gemini key")
            return false
        }
        return try {
            val prefs = getEncryptedPrefs(context) ?: return false
            val success = prefs.edit().putString(KEY_GEMINI_API_KEY, trimmed).commit()
            if (success) {
                // Also ensure any lingering legacy plaintext copy is scrubbed
                try {
                    val legacyPrefs = context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
                    if (legacyPrefs.contains(LEGACY_KEY_GEMINI)) {
                        legacyPrefs.edit().remove(LEGACY_KEY_GEMINI).commit()
                    }
                    isMigrated.set(true)
                } catch (ignored: Exception) {}
                cachedDecryptedKey = trimmed
            }
            success
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save encrypted key: ${e.message}")
            false
        }
    }

    @Synchronized
    fun getGeminiApiKey(context: Context): String {
        cachedDecryptedKey?.let { return it }

        migrateLegacyKeyIfNeeded(context)
        return try {
            val prefs = getEncryptedPrefs(context) ?: return ""
            val raw = prefs.getString(KEY_GEMINI_API_KEY, "")?.trim() ?: ""
            // Validate: API keys must be valid ASCII without non-ASCII or Arabic characters
            val key = if (raw.isNotEmpty() && !isValidAsciiApiKey(raw)) {
                Log.w(TAG, "Corrupt or non-ASCII Gemini key detected in prefs; ignoring.")
                ""
            } else {
                raw
            }
            cachedDecryptedKey = key
            key
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decrypt API key: ${e.message}")
            ""
        }
    }

    fun isKeystoreFunctional(context: Context): Boolean {
        return getEncryptedPrefs(context) != null
    }
}
