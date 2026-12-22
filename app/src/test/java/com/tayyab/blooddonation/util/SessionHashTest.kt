package com.tayyab.blooddonation.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for the local password-hash format in [Session].
 *
 * Passwords are hashed with PBKDF2WithHmacSHA256 (200,000 iterations, 256-bit
 * key, random 16-byte salt) and stored as
 * `pbkdf2$<iterations>$<salt hex>$<hash hex>`. This is the offline-fallback
 * login path; Supabase Auth remains the main login. Nothing here touches
 * Android storage or the network.
 */
class SessionHashTest {

    private val saltHex = "00112233445566778899aabbccddeeff"
    private val hashHex = "ab".repeat(32)

    private fun stored(iterations: String, salt: String, hash: String): String =
        "pbkdf2" + "$" + iterations + "$" + salt + "$" + hash

    @Test
    fun `a new hash uses the versioned PBKDF2 format`() {
        val parts = Session.hashPassword("correct horse battery staple").split("$")
        assertEquals(4, parts.size)
        assertEquals("pbkdf2", parts[0])
        assertEquals("200000", parts[1])
        assertEquals(Session.PBKDF2_ITERATIONS, parts[1].toInt())
        assertEquals(32, parts[2].length) // 16-byte salt as hex
        assertEquals(64, parts[3].length) // 256-bit hash as hex
        assertTrue(parts[2].all { it in "0123456789abcdef" })
        assertTrue(parts[3].all { it in "0123456789abcdef" })
    }

    @Test
    fun `the same password hashes differently every time because the salt is random`() {
        val a = Session.hashPassword("same password")
        val b = Session.hashPassword("same password")
        assertNotEquals(a, b)
        assertEquals(Session.PasswordCheck.OK, Session.checkPassword(a, "same password"))
        assertEquals(Session.PasswordCheck.OK, Session.checkPassword(b, "same password"))
    }

    @Test
    fun `the correct password verifies`() {
        val hash = Session.hashPassword("s3cret pass phrase")
        assertEquals(Session.PasswordCheck.OK, Session.checkPassword(hash, "s3cret pass phrase"))
    }

    @Test
    fun `a wrong password fails without throwing`() {
        val hash = Session.hashPassword("right password")
        assertEquals(Session.PasswordCheck.WRONG, Session.checkPassword(hash, "wrong password"))
        assertEquals(Session.PasswordCheck.WRONG, Session.checkPassword(hash, ""))
    }

    @Test
    fun `a legacy single-round SHA-256 hash is recognised as the old format`() {
        val legacy = "0123456789abcdef".repeat(4) // 64 hex chars, no pbkdf2$ prefix
        assertTrue(Session.needsRehash(legacy))
        assertEquals(Session.PasswordCheck.LEGACY_FORMAT, Session.checkPassword(legacy, "anything"))
    }

    @Test
    fun `a current hash does not need a rehash`() {
        assertFalse(Session.needsRehash(Session.hashPassword("password")))
    }

    @Test
    fun `a weaker iteration count is flagged for rehash and cannot verify offline`() {
        val weak = stored("1000", saltHex, hashHex)
        assertTrue(Session.needsRehash(weak))
        assertEquals(Session.PasswordCheck.LEGACY_FORMAT, Session.checkPassword(weak, "anything"))
    }

    @Test
    fun `a missing or blank stored hash fails safely`() {
        assertTrue(Session.needsRehash(null))
        assertEquals(Session.PasswordCheck.WRONG, Session.checkPassword(null, "anything"))
        assertEquals(Session.PasswordCheck.WRONG, Session.checkPassword("", "anything"))
        assertEquals(Session.PasswordCheck.WRONG, Session.checkPassword("   ", "anything"))
    }

    @Test
    fun `malformed hash strings fail safely without crashing`() {
        // Only three parts: the hash is missing.
        assertEquals(
            Session.PasswordCheck.LEGACY_FORMAT,
            Session.checkPassword("pbkdf2" + "$" + "200000" + "$" + "abc", "password")
        )
        // Iterations that are not a number need a rehash rather than a crash.
        assertTrue(Session.needsRehash(stored("many", saltHex, hashHex)))
        // Non-hex salt cannot be decoded: treated as an unusable legacy hash.
        assertEquals(
            Session.PasswordCheck.LEGACY_FORMAT,
            Session.checkPassword(stored("200000", "zz", hashHex), "password")
        )
        // Valid hex but the wrong digest length is simply a wrong password.
        assertEquals(
            Session.PasswordCheck.WRONG,
            Session.checkPassword(stored("200000", saltHex, "0011"), "password")
        )
    }
}
