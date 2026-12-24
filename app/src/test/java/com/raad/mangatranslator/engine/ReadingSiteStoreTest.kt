package com.raad.mangatranslator.engine

import android.content.SharedPreferences
import com.raad.mangatranslator.util.ReadingSiteStore
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class ReadingSiteStoreTest {
    private fun preferences(): SharedPreferences {
        val values = mutableMapOf<String, String>()
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> values[args!![0] as String] ?: args[1]
                "edit" -> {
                    val staged = mutableMapOf<String, String>()
                    Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, call, data ->
                        when (call.name) {
                            "putString" -> { staged[data!![0] as String] = data[1] as String; proxy }
                            "commit" -> { values.putAll(staged); true }
                            else -> null
                        }
                    }
                }
                else -> null
            }
        } as SharedPreferences
    }

    @Test fun categoriesRemainIndependentAcrossStoreInstances() {
        val prefs = preferences()
        val first = ReadingSiteStore(prefs)
        val arabic = first.add("ar", "Arabic", "example.com/ar")
        val english = first.add("en", "English", "https://example.com/en")
        val reopened = ReadingSiteStore(prefs)
        assertEquals(listOf(arabic), reopened.list("ar"))
        assertEquals(listOf(english), reopened.list("en"))
        assertTrue(reopened.remove("ar", arabic.id))
        assertTrue(reopened.list("ar").isEmpty())
        assertEquals(listOf(english), reopened.list("en"))
    }

    @Test fun rejectsInvalidSchemesAndDuplicateLinks() {
        val store = ReadingSiteStore(preferences())
        assertNull(ReadingSiteStore.normalizeUrl("javascript:alert(1)"))
        assertNull(ReadingSiteStore.normalizeUrl("ftp://example.com"))
        store.add("ar", "", "example.com")
        try { store.add("ar", "Again", "https://example.com"); fail("duplicate accepted") }
        catch (_: IllegalArgumentException) {}
    }
}
