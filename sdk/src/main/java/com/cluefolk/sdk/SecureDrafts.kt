package com.cluefolk.sdk

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Names a game account's local records: SHA-256 hex of its namespace (project, API origin, player). */
internal fun accountHash(namespace: String): String =
    MessageDigest.getInstance("SHA-256").digest(namespace.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

// Called only on the SDK's storage I/O executor. Neither keys nor plaintext enter
// WebView storage, and AES-GCM binds every record to its game account and draft.
// A record is named after a hash of its account and the draft key ("new" or a
// conversation ID), so one account's drafts can be moved or cleared alone.
internal class SecureDrafts(
    private val preferences: SharedPreferences,
    private val key: () -> SecretKey,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Null when there is no draft or it is older than 30 days. */
    fun read(namespace: String, draft: String): String? {
        val name = name(namespace, draft)
        if (preferences.getLong("time.$name", 0) < clock() - TTL) return null
        val raw = preferences.getString("entry.$name", null) ?: return null
        return unseal(raw, namespace, draft)
    }

    fun write(namespace: String, draft: String, content: String?) {
        val name = name(namespace, draft)
        val editor = preferences.let(SharedPreferences::edit)
        if (content == null) {
            editor.remove("entry.$name").remove("time.$name")
        } else {
            val now = clock()
            editor.putString("entry.$name", seal(namespace, draft, content)).putLong("time.$name", now)
            val entries = preferences.all.filterKeys { it.startsWith("time.") }.entries.sortedBy { it.value as? Long ?: 0 }
            val keep = entries.filter { (it.value as? Long ?: 0) >= now - TTL && it.key != "time.$name" }
                .takeLast(LIMIT - 1).map { it.key }.toSet()
            entries.filter { it.key != "time.$name" && it.key !in keep }.forEach {
                editor.remove(it.key).remove("entry." + it.key.removePrefix("time."))
            }
        }
        // KTX edit(commit=true) discards this result; a draft acknowledgement
        // must instead confirm that its synchronous write succeeded.
        check(editor.commit())
    }

    /**
     * Re-keys every draft of [from] to [to] (an anonymous player merged into a verified one).
     * Where both have the same draft, the newer one stays. Unreadable drafts are dropped; a key
     * failure throws before anything changes.
     */
    fun move(from: String, to: String) {
        if (from == to) return
        val prefix = "time." + accountHash(from) + "."
        val drafts = preferences.all.keys.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        if (drafts.isEmpty()) return
        key()
        val editor = preferences.let(SharedPreferences::edit)
        for (draft in drafts) {
            val source = accountHash(from) + "." + draft
            editor.remove("entry.$source").remove("time.$source")
            if (!DRAFT.matches(draft)) continue
            val time = preferences.getLong("time.$source", 0)
            val raw = preferences.getString("entry.$source", null)
            if (time < clock() - TTL || raw == null) continue
            val content = try {
                unseal(raw, from, draft)
            } catch (_: GeneralSecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } ?: continue
            val target = name(to, draft)
            if (preferences.contains("entry.$target") && preferences.getLong("time.$target", 0) >= time) continue
            editor.putString("entry.$target", seal(to, draft, content)).putLong("time.$target", time)
        }
        check(editor.commit())
    }

    /** Deletes the drafts of one game account; other accounts keep theirs. */
    fun clear(namespace: String) {
        val prefix = accountHash(namespace) + "."
        val editor = preferences.let(SharedPreferences::edit)
        preferences.all.keys.filter { it.startsWith("entry.$prefix") || it.startsWith("time.$prefix") }.forEach { editor.remove(it) }
        check(editor.commit())
    }

    private fun seal(namespace: String, draft: String, content: String): String {
        val data = content.toByteArray(Charsets.UTF_8)
        require(data.size <= MAX_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(binding(namespace, draft))
        return Base64Url.encode(cipher.iv + cipher.doFinal(data))
    }

    // A malformed record throws IllegalArgumentException, a forged or foreign one AEADBadTagException.
    private fun unseal(raw: String, namespace: String, draft: String): String {
        val data = Base64Url.decode(raw)
        require(data.size in IV_SIZE + TAG_SIZE + 1..IV_SIZE + MAX_BYTES + TAG_SIZE)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_SIZE * 8, data, 0, IV_SIZE))
        cipher.updateAAD(binding(namespace, draft))
        return String(cipher.doFinal(data, IV_SIZE, data.size - IV_SIZE), Charsets.UTF_8)
    }

    private fun name(namespace: String, draft: String): String {
        require(DRAFT.matches(draft))
        return accountHash(namespace) + "." + draft
    }

    private fun binding(namespace: String, draft: String) = "$namespace/$draft".toByteArray(Charsets.UTF_8)

    companion object {
        const val LIMIT = 20
        const val MAX_BYTES = 102_400
        private const val TTL = 30L * 86_400_000
        private const val IV_SIZE = 12
        private const val TAG_SIZE = 16
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val ALIAS = "cluefolk.drafts"
        /** The widget's draft keys: "new" (the message that starts a conversation) or a conversation ID. */
        val DRAFT = Regex("new|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

        fun open(context: Context) = SecureDrafts(context.getSharedPreferences("cluefolk.drafts", Context.MODE_PRIVATE), ::keystoreKey)

        private fun keystoreKey(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        }
    }
}
