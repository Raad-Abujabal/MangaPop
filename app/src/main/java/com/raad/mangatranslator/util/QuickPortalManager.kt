package com.raad.mangatranslator.util

import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

data class PortalSite(
    val id: String,
    val title: String,
    val url: String,
    val readingMode: String = "manga", // "manga" or "novel"
    val sourceLang: String = "auto",   // "auto", "en", "ja", "ko", "zh"
    val isPrivateVault: Boolean = false,
    val isBuiltIn: Boolean = false,
    val badgeText: String = "MANHWA"
)

/**
 * Manages the Quick-Launch Portal Hub (built-in global Manga/Manhwa/Novel portals + user custom
 * links + encrypted private/+18 vault + last visited URL resume).
 * Designed with pure SharedPreferences dependency injection so it is 100% unit-testable on the JVM.
 */
object QuickPortalManager {
    private const val KEY_CUSTOM_PUBLIC_SITES = "portal_custom_public_sites_v1"
    private const val KEY_VAULT_PRIVATE_SITES = "portal_vault_private_sites_v1"
    private const val KEY_LAST_VISITED_URL = "portal_last_visited_url_v1"
    private const val KEY_LAST_VISITED_TITLE = "portal_last_visited_title_v1"
    private const val KEY_LAST_VISITED_MODE = "portal_last_visited_mode_v1"

    private val gson = Gson()

    val builtInPublicSites: List<PortalSite> = listOf(
        PortalSite(
            id = "builtin_mangadex",
            title = "MangaDex",
            url = "https://mangadex.org",
            readingMode = "manga",
            sourceLang = "en",
            isPrivateVault = false,
            isBuiltIn = true,
            badgeText = "MANGA • EN/JA"
        ),
        PortalSite(
            id = "builtin_webtoons",
            title = "WEBTOON",
            url = "https://www.webtoons.com/en/",
            readingMode = "manga",
            sourceLang = "en",
            isPrivateVault = false,
            isBuiltIn = true,
            badgeText = "MANHWA • EN"
        ),
        PortalSite(
            id = "builtin_bato",
            title = "Bato.to",
            url = "https://bato.to",
            readingMode = "manga",
            sourceLang = "en",
            isPrivateVault = false,
            isBuiltIn = true,
            badgeText = "MANHWA • FULL"
        ),
        PortalSite(
            id = "builtin_comick",
            title = "ComicK",
            url = "https://comick.io",
            readingMode = "manga",
            sourceLang = "en",
            isPrivateVault = false,
            isBuiltIn = true,
            badgeText = "MANGA/MANHWA"
        ),
        PortalSite(
            id = "builtin_naver_webtoon",
            title = "Naver Webtoon (RAW)",
            url = "https://m.comic.naver.com",
            readingMode = "manga",
            sourceLang = "ko",
            isPrivateVault = false,
            isBuiltIn = true,
            badgeText = "RAW • KO"
        ),
        PortalSite(
            id = "builtin_royalroad",
            title = "RoyalRoad Novels",
            url = "https://www.royalroad.com",
            readingMode = "novel",
            sourceLang = "en",
            isPrivateVault = false,
            isBuiltIn = true,
            badgeText = "NOVEL • EN"
        )
    )

    /**
     * Normalizes user-entered URL or domain into a valid HTTPS/HTTP URL.
     * Supports bare domains (e.g. "example.com/chapter-1" -> "https://example.com/chapter-1").
     */
    fun normalizeUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
        // Basic sanity check: must contain a dot or localhost after scheme
        val hostPart = withScheme.substringAfter("://").substringBefore("/")
        if (hostPart.isBlank() || (!hostPart.contains('.') && !hostPart.startsWith("localhost"))) {
            return null
        }
        return withScheme
    }

    /**
     * Infers a clean display title from a URL if the user leaves the title field blank.
     */
    fun inferTitleFromUrl(url: String): String {
        val normalized = normalizeUrl(url) ?: return "Custom Site"
        val host = normalized.substringAfter("://").substringBefore("/").removePrefix("www.").removePrefix("m.")
        val base = host.substringBeforeLast(".")
        return base.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }.ifBlank { host }
    }

    fun getPublicSites(regularPrefs: SharedPreferences): List<PortalSite> {
        val custom = loadSiteList(regularPrefs, KEY_CUSTOM_PUBLIC_SITES, isPrivate = false)
        return builtInPublicSites + custom
    }

    fun getPrivateVaultSites(encryptedPrefs: SharedPreferences): List<PortalSite> {
        return loadSiteList(encryptedPrefs, KEY_VAULT_PRIVATE_SITES, isPrivate = true)
    }

    fun addCustomSite(
        targetPrefs: SharedPreferences,
        title: String,
        rawUrl: String,
        readingMode: String = "manga",
        sourceLang: String = "auto",
        isPrivateVault: Boolean = false
    ): PortalSite? {
        val normalizedUrl = normalizeUrl(rawUrl) ?: return null
        val cleanTitle = title.trim().ifEmpty { inferTitleFromUrl(normalizedUrl) }
        val mode = if (readingMode == "novel") "novel" else "manga"
        val lang = sourceLang.ifBlank { "auto" }
        val badge = if (isPrivateVault) {
            "PRIVATE • ${mode.uppercase()}"
        } else {
            "CUSTOM • ${mode.uppercase()}"
        }

        val key = if (isPrivateVault) KEY_VAULT_PRIVATE_SITES else KEY_CUSTOM_PUBLIC_SITES
        val existing = loadSiteList(targetPrefs, key, isPrivateVault).toMutableList()

        // Deduplicate by normalized URL (update existing if same URL)
        val existingIdx = existing.indexOfFirst { it.url.equals(normalizedUrl, ignoreCase = true) }
        val newSite = PortalSite(
            id = if (existingIdx >= 0) existing[existingIdx].id else "user_${System.currentTimeMillis()}_${existing.size}",
            title = cleanTitle,
            url = normalizedUrl,
            readingMode = mode,
            sourceLang = lang,
            isPrivateVault = isPrivateVault,
            isBuiltIn = false,
            badgeText = badge
        )
        if (existingIdx >= 0) {
            existing[existingIdx] = newSite
        } else {
            existing.add(0, newSite)
        }
        saveSiteList(targetPrefs, key, existing)
        return newSite
    }

    /**
     * Bulk-imports multiple lines of URLs or `Title | URL` entries into either the Public hub
     * or the Encrypted Private (+18) Vault. Returns the number of valid sites added.
     */
    fun importBatchLinks(
        targetPrefs: SharedPreferences,
        multilineText: String,
        readingMode: String = "manga",
        isPrivateVault: Boolean = false
    ): Int {
        var addedCount = 0
        val lines = multilineText.lines()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = if (line.contains("|")) {
                line.split("|", limit = 2)
            } else if (line.contains(" - ") && line.substringAfter(" - ").contains(".")) {
                line.split(" - ", limit = 2)
            } else {
                listOf("", line)
            }
            val titlePart = parts[0].trim()
            val urlPart = parts[1].trim()
            val added = addCustomSite(
                targetPrefs = targetPrefs,
                title = titlePart,
                rawUrl = urlPart,
                readingMode = readingMode,
                isPrivateVault = isPrivateVault
            )
            if (added != null) {
                addedCount++
            }
        }
        return addedCount
    }

    fun removeCustomSite(
        targetPrefs: SharedPreferences,
        siteId: String,
        isPrivateVault: Boolean
    ): Boolean {
        val key = if (isPrivateVault) KEY_VAULT_PRIVATE_SITES else KEY_CUSTOM_PUBLIC_SITES
        val existing = loadSiteList(targetPrefs, key, isPrivateVault).toMutableList()
        val removed = existing.removeAll { it.id == siteId && !it.isBuiltIn }
        if (removed) {
            saveSiteList(targetPrefs, key, existing)
        }
        return removed
    }

    fun recordLastVisited(
        prefs: SharedPreferences,
        title: String,
        url: String,
        readingMode: String
    ) {
        val normalized = normalizeUrl(url) ?: return
        prefs.edit()
            .putString(KEY_LAST_VISITED_TITLE, title.trim().ifEmpty { inferTitleFromUrl(normalized) })
            .putString(KEY_LAST_VISITED_URL, normalized)
            .putString(KEY_LAST_VISITED_MODE, if (readingMode == "novel") "novel" else "manga")
            .apply()
    }

    fun getLastVisited(prefs: SharedPreferences): PortalSite? {
        val url = prefs.getString(KEY_LAST_VISITED_URL, null)?.takeIf { it.isNotBlank() } ?: return null
        val title = prefs.getString(KEY_LAST_VISITED_TITLE, null).orEmpty().ifBlank { inferTitleFromUrl(url) }
        val mode = prefs.getString(KEY_LAST_VISITED_MODE, "manga") ?: "manga"
        return PortalSite(
            id = "last_visited",
            title = title,
            url = url,
            readingMode = mode,
            badgeText = "RESUME"
        )
    }

    private fun loadSiteList(
        prefs: SharedPreferences,
        key: String,
        isPrivate: Boolean
    ): List<PortalSite> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        return try {
            val arr = JsonParser.parseString(raw).asJsonArray
            val list = mutableListOf<PortalSite>()
            for (elem in arr) {
                if (!elem.isJsonObject) continue
                val obj = elem.asJsonObject
                val id = obj.get("id")?.asString ?: continue
                val title = obj.get("title")?.asString ?: continue
                val url = obj.get("url")?.asString ?: continue
                val mode = obj.get("readingMode")?.asString ?: "manga"
                val lang = obj.get("sourceLang")?.asString ?: "auto"
                val badge = obj.get("badgeText")?.asString ?: if (isPrivate) "PRIVATE • MANGA" else "CUSTOM • MANGA"
                list.add(
                    PortalSite(
                        id = id,
                        title = title,
                        url = url,
                        readingMode = mode,
                        sourceLang = lang,
                        isPrivateVault = isPrivate,
                        isBuiltIn = false,
                        badgeText = badge
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveSiteList(
        prefs: SharedPreferences,
        key: String,
        sites: List<PortalSite>
    ) {
        val arr = JsonArray()
        for (s in sites) {
            val obj = JsonObject().apply {
                addProperty("id", s.id)
                addProperty("title", s.title)
                addProperty("url", s.url)
                addProperty("readingMode", s.readingMode)
                addProperty("sourceLang", s.sourceLang)
                addProperty("badgeText", s.badgeText)
            }
            arr.add(obj)
        }
        prefs.edit().putString(key, gson.toJson(arr)).commit()
    }
}
