package com.cluefolk.sdk

import java.util.Base64
import java.util.Random
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTest {
    @Test
    fun onlyACompleteHistoryPageCanSeedTheWidget() {
        val complete = JSONObject("""{"conversations":[{"id":"c"}],"messages":[{"id":"m"}],"nextCursor":""}""")
        assertEquals(complete, completeHistory(complete))
        assertNull(completeHistory(null))
        assertNull(completeHistory(JSONObject(complete.toString()).put("nextCursor", "next")))
        assertNull(completeHistory(JSONObject(complete.toString()).put("nextCursor", JSONObject.NULL)))
        assertNull(completeHistory(JSONObject("""{"conversations":[],"messages":[null],"nextCursor":""}""")))
    }

    @Test
    fun unreadCountDistinguishesZeroFromAnInvalidResponse() {
        assertEquals(0, parseUnreadCount(JSONObject("""{"count":0}""").opt("count")))
        assertEquals(7, parseUnreadCount(JSONObject("""{"count":7.0}""").opt("count")))
        for (invalid in listOf(null, JSONObject.NULL, "7", true, -1, 1.5, Int.MAX_VALUE.toLong() + 1)) {
            assertThrows("count=$invalid", RuntimeException::class.java) { parseUnreadCount(invalid) }
        }
    }

    @Test
    fun installSecretIs43Base64UrlCharactersOf32Bytes() {
        repeat(64) {
            val secret = InstallSecret.generate()
            assertEquals(43, secret.length)
            assertTrue(secret, InstallSecret.valid(secret))
            assertTrue(secret, secret.matches(Regex("[A-Za-z0-9_-]{43}")))
            assertEquals(32, Base64.getUrlDecoder().decode(secret).size)
        }
        assertNotEquals(InstallSecret.generate(), InstallSecret.generate())
    }

    @Test
    fun base64UrlIsUnpaddedAndRoundTrips() {
        val random = Random(7)
        for (size in 0..40) {
            val bytes = ByteArray(size).also(random::nextBytes)
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            assertEquals(encoded, Base64Url.encode(bytes))
            assertArrayEquals(bytes, Base64Url.decode(encoded))
        }
        for (malformed in listOf("A", "AAAAA", "AA==", "A+A/", "AA AA", "AA\nA"))
            assertThrows(malformed, IllegalArgumentException::class.java) { Base64Url.decode(malformed) }
    }

    private fun jwt(payload: String) = listOf("""{"alg":"ES256","typ":"cluefolk-identity+jwt"}""", payload)
        .joinToString(".") { Base64Url.encode(it.toByteArray()) } + "." + Base64Url.encode(ByteArray(64) { 7 })

    @Test
    fun identityTokenSubjectIsReadWithoutVerifying() {
        assertEquals("hero#1", IdentityToken.subject(jwt("""{"sub":"hero#1","exp":1}""")))
        assertEquals("Пётр", IdentityToken.subject(jwt("""{"sub":"Пётр"}""")))
        assertEquals("x".repeat(256), IdentityToken.subject(jwt("""{"sub":"${"x".repeat(256)}"}""")))
        for (token in listOf(
            "", "not-a-token", "a.b", "a.b.c.d",
            jwt("""{"sub":""}"""), jwt("""{"sub":7}"""), jwt("""{"sub":null}"""), jwt("""{"iss":"game"}"""),
            jwt("""{"sub":"${"x".repeat(257)}"}"""), jwt("[]"), jwt("not json"),
            "e30.e30=.sig", "e30.%%%.sig",
        )) assertNull(token, IdentityToken.subject(token))
    }

    @Test
    fun signingInAgainAsTheSamePlayerNeedsNoRequest() {
        val now = 1_700_000_000_000L
        val day = 86_400_000L
        val verified = Session("token", now + day, "player", "verified", "hero#1", "")
        val subject = IdentityToken.subject(jwt("""{"sub":"hero#1"}"""))
        assertTrue(IdentityToken.alreadySignedIn(verified, subject, now))
        // Another player, an anonymous or missing session, or one about to expire signs in again.
        assertFalse(IdentityToken.alreadySignedIn(verified, "hero#2", now))
        assertFalse(IdentityToken.alreadySignedIn(verified, null, now))
        assertFalse(IdentityToken.alreadySignedIn(null, subject, now))
        assertFalse(IdentityToken.alreadySignedIn(Session("token", now + day, "player", "anonymous", null, "hero#1"), subject, now))
        assertFalse(IdentityToken.alreadySignedIn(verified.copy(expires = now + 30_000), subject, now))
        assertTrue(IdentityToken.alreadySignedIn(verified.copy(expires = now + 30_001), subject, now))
    }

    @Test
    fun accountValuesFollowOnlyTheSamePlayerOrAConfirmedAnonymousMerge() {
        val alice = Session("alice", 123_456, "player-a", "verified", "alice", "")
        val bob = Session("bob", 123_456, "player-b", "verified", "bob", "")
        val anonymous = Session("anon", 123_456, "anonymous", "anonymous", null, "alice")
        assertTrue(alice.keepsAccountData(alice.copy(token = "refreshed"), false))
        assertFalse(alice.keepsAccountData(bob, false))
        assertFalse(alice.keepsAccountData(bob, true))
        assertTrue(anonymous.keepsAccountData(alice, true))
        assertFalse(anonymous.keepsAccountData(bob, false))
        assertTrue(anonymous.keepsAccountData(anonymous.copy(token = "refreshed"), false))
    }

    @Test
    fun malformedInstallSecretsAreInvalid() {
        assertFalse(InstallSecret.valid("A".repeat(42)))
        assertFalse(InstallSecret.valid("A".repeat(44)))
        assertFalse(InstallSecret.valid("A".repeat(42) + "+"))
        assertFalse(InstallSecret.valid("A".repeat(42) + "="))
    }

    @Test
    fun sessionResponsesAndStoredSessionsParse() {
        val anonymous = JSONObject().put("sessionToken", "token").put("sessionExpiresAt", "2026-11-27T12:00:00.5Z")
            .put("playerId", "player").put("playerKind", "anonymous").put("externalUserId", JSONObject.NULL)
            .put("claimedExternalId", "hero#1").put("eventCursor", "12345:0").put("merged", false)
        val session = Session.parse(anonymous, Timestamps.parseRfc3339(anonymous.getString("sessionExpiresAt")))
        assertEquals("anonymous", session.kind)
        assertNull(session.externalUserId)
        assertEquals("hero#1", session.claimedExternalId)
        val stored = session.toJSON()
        assertEquals(session, Session.parse(stored, stored.getLong("expires")))
        val verified = JSONObject(anonymous.toString()).put("playerKind", "verified").put("externalUserId", "user-1")
        assertEquals("user-1", Session.parse(verified, 1L).externalUserId)
        assertThrows(IllegalArgumentException::class.java) {
            Session.parse(JSONObject(anonymous.toString()).put("playerKind", "verified"), 1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Session.parse(JSONObject(anonymous.toString()).put("playerKind", "guest"), 1L)
        }
    }
}
