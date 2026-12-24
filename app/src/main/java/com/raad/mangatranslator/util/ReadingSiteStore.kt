package com.raad.mangatranslator.util

import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.net.URI
import java.util.UUID

data class ReadingSite(val id: String, val title: String, val url: String)

/** Separate user-owned lists; malformed existing data is never overwritten. */
class ReadingSiteStore(private val prefs: SharedPreferences) {
    private val gson = Gson()
    private fun key(category: String): String {
        require(category == "ar" || category == "en")
        return "reading_sites_v1_$category"
    }

    @Synchronized fun list(category: String): List<ReadingSite> {
        val raw = prefs.getString(key(category), null) ?: return emptyList()
        val array = JsonParser.parseString(raw).asJsonArray
        return array.map {
            val o = it.asJsonObject
            ReadingSite(o.get("id").asString, o.get("title").asString, o.get("url").asString)
        }
    }

    @Synchronized fun add(category: String, title: String, input: String): ReadingSite {
        val url = normalizeUrl(input) ?: throw IllegalArgumentException("رابط الموقع غير صالح")
        val previous = list(category)
        require(previous.none { it.url == url }) { "الموقع موجود في هذه القائمة" }
        val name = title.trim().ifEmpty { URI(url).host.removePrefix("www.") }
        require(name.length <= 120) { "اسم الموقع طويل جداً" }
        val site = ReadingSite(UUID.randomUUID().toString(), name, url)
        check(prefs.edit().putString(key(category), gson.toJson(previous + site)).commit()) { "تعذّر حفظ الموقع" }
        return site
    }

    @Synchronized fun remove(category: String, id: String): Boolean {
        val previous = list(category)
        val updated = previous.filterNot { it.id == id }
        if (updated.size == previous.size) return false
        check(prefs.edit().putString(key(category), gson.toJson(updated)).commit()) { "تعذّر حذف الموقع" }
        return true
    }

    companion object {
        fun normalizeUrl(input: String): String? {
            val text = input.trim()
            if (text.isEmpty() || text.any { it.isWhitespace() || it.isISOControl() }) return null
            val candidate = if (Regex("^[A-Za-z][A-Za-z0-9+.-]*://").containsMatchIn(text)) text else "https://$text"
            return try {
                val uri = URI(candidate)
                if (!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) return null
                if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.port !in -1..65535) return null
                uri.toASCIIString()
            } catch (_: Exception) { null }
        }
    }
}
