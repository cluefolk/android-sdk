package com.cluefolk.sdk

import android.content.SharedPreferences
import java.io.IOException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

// AndroidKeyStore and SharedPreferences files are unavailable in JVM tests; a plain AES key
// and an in-memory SharedPreferences exercise the same records.
class SecureDraftsTest {
    private val anonymous = "project/https://cluefolk.com/anonymous-player"
    private val verified = "project/https://cluefolk.com/verified-player"
    private val conversation = "0b6a9c3e-7d1f-4e2a-9c58-3f0e2d1b4a77"
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val preferences = MemoryPreferences()
    private var now = 1_700_000_000_000L

    private fun store(key: () -> SecretKey = { this.key }) = SecureDrafts(preferences, key, { now })

    private fun draft(body: String) = """{"body":"$body"}"""

    @Test
    fun roundTripStoresOnlyCiphertextUnderTheAccountHash() {
        val drafts = store()
        drafts.write(anonymous, "new", draft("my gems are gone"))
        assertEquals(draft("my gems are gone"), drafts.read(anonymous, "new"))
        assertEquals(setOf("entry.${accountHash(anonymous)}.new", "time.${accountHash(anonymous)}.new"), preferences.values.keys)
        assertFalse(preferences.values.values.any { it.toString().contains("gems") || it.toString().contains("anonymous") })
        drafts.write(anonymous, "new", null)
        assertNull(drafts.read(anonymous, "new"))
        assertTrue(preferences.values.isEmpty())
    }

    @Test
    fun anotherAccountCannotReadADraft() {
        val drafts = store()
        drafts.write(anonymous, conversation, draft("hi"))
        assertNull(drafts.read(verified, conversation))
        // The AAD binds the record to its account and draft key, not only its name.
        val name = accountHash(anonymous) + "." + conversation
        preferences.values["entry.${accountHash(verified)}.$conversation"] = preferences.values.getValue("entry.$name")
        preferences.values["time.${accountHash(verified)}.$conversation"] = now
        assertThrows(javax.crypto.AEADBadTagException::class.java) { drafts.read(verified, conversation) }
        assertThrows(IllegalArgumentException::class.java) { drafts.read(anonymous, "../other") }
    }

    @Test
    fun moveReKeysDraftsToTheMergedAccount() {
        val drafts = store()
        drafts.write(anonymous, "new", draft("anonymous new"))
        drafts.write(anonymous, conversation, draft("anonymous reply"))
        now += 1_000
        drafts.write(verified, "new", draft("verified new"))
        drafts.write(anonymous, "1b6a9c3e-7d1f-4e2a-9c58-3f0e2d1b4a77", draft("broken"))
        preferences.values["entry.${accountHash(anonymous)}.1b6a9c3e-7d1f-4e2a-9c58-3f0e2d1b4a77"] = "AAAA"
        drafts.move(anonymous, verified)
        assertTrue(preferences.values.keys.none { it.contains(accountHash(anonymous)) })
        assertEquals(draft("anonymous reply"), drafts.read(verified, conversation))
        // The verified player's newer draft stays.
        assertEquals(draft("verified new"), drafts.read(verified, "new"))
        assertNull(drafts.read(verified, "1b6a9c3e-7d1f-4e2a-9c58-3f0e2d1b4a77"))
        assertEquals(4, preferences.values.size)
        // A moved draft keeps its age.
        assertEquals(now - 1_000, preferences.values["time.${accountHash(verified)}.$conversation"])
    }

    @Test
    fun moveReplacesAnOlderDraftOfTheMergedAccount() {
        val drafts = store()
        drafts.write(verified, "new", draft("verified new"))
        now += 1_000
        drafts.write(anonymous, "new", draft("anonymous new"))
        drafts.move(anonymous, verified)
        assertEquals(draft("anonymous new"), drafts.read(verified, "new"))
        assertNull(drafts.read(anonymous, "new"))
        drafts.move(verified, verified)
        drafts.move(anonymous, verified)
        assertEquals(draft("anonymous new"), drafts.read(verified, "new"))
    }

    @Test
    fun moveWithAKeyFailureChangesNothing() {
        store().write(anonymous, "new", draft("kept"))
        val before = HashMap(preferences.values)
        assertThrows(IOException::class.java) { store { throw IOException("Keystore unavailable") }.move(anonymous, verified) }
        assertEquals(before, preferences.values)
    }

    @Test
    fun clearRemovesOnlyThatAccountsDrafts() {
        val drafts = store()
        drafts.write(anonymous, "new", draft("a"))
        drafts.write(anonymous, conversation, draft("b"))
        drafts.write(verified, "new", draft("c"))
        drafts.clear(anonymous)
        assertNull(drafts.read(anonymous, "new"))
        assertNull(drafts.read(anonymous, conversation))
        assertEquals(draft("c"), drafts.read(verified, "new"))
        assertEquals(2, preferences.values.size)
    }

    @Test
    fun expiredDraftsReadAsMissingAndAreNotMoved() {
        val drafts = store()
        drafts.write(anonymous, "new", draft("old"))
        now += 30L * 86_400_000 + 1
        assertNull(drafts.read(anonymous, "new"))
        drafts.move(anonymous, verified)
        assertNull(drafts.read(verified, "new"))
        assertTrue(preferences.values.isEmpty())
    }

    @Test
    fun keepsTheNewestDrafts() {
        val drafts = store()
        val ids = (0 until SecureDrafts.LIMIT + 3).map { "00000000-0000-4000-8000-%012x".format(it) }
        for (id in ids) {
            now += 1_000
            drafts.write(anonymous, id, draft(id))
        }
        assertEquals(SecureDrafts.LIMIT * 2, preferences.values.size)
        for (id in ids.take(3)) assertNull(drafts.read(anonymous, id))
        for (id in ids.drop(3)) assertEquals(draft(id), drafts.read(anonymous, id))
    }

    private class MemoryPreferences : SharedPreferences {
        val values = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            values[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class Editor : SharedPreferences.Editor {
            private val changes = LinkedHashMap<String, Any?>()
            private val removed = LinkedHashSet<String>()
            private var cleared = false

            private fun put(key: String?, value: Any?) = apply { changes[key!!] = value; removed.remove(key) }
            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values)
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?) = apply { removed.add(key!!); changes.remove(key) }
            override fun clear() = apply { cleared = true }
            override fun commit(): Boolean {
                if (cleared) values.clear()
                removed.forEach { values.remove(it) }
                values.putAll(changes)
                return true
            }
            override fun apply() { commit() }
        }
    }
}
