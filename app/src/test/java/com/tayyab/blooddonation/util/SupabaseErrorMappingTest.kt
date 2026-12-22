package com.tayyab.blooddonation.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-JVM tests for the error and response mapping in [SupabaseClient] and
 * [SupabaseAuth]. Every input is a fake JSON or text body — there is no
 * network call, no live Supabase and no real token anywhere in this file.
 */
class SupabaseErrorMappingTest {

    // ---------------------------------------------- SupabaseClient.serverReason

    @Test
    fun `an empty or null error body has no reason`() {
        assertNull(SupabaseClient.serverReason(null))
        assertNull(SupabaseClient.serverReason(""))
        assertNull(SupabaseClient.serverReason("   "))
    }

    @Test
    fun `a PostgREST message is returned`() {
        assertEquals(
            "new row violates row-level security policy for table \"donations\"",
            SupabaseClient.serverReason(
                """{"code":"42501","message":"new row violates row-level security policy for table \"donations\"","details":null}"""
            )
        )
    }

    @Test
    fun `a short hint is appended to the message`() {
        assertEquals(
            "duplicate key value violates unique constraint (hint: booking already exists)",
            SupabaseClient.serverReason(
                """{"message":"duplicate key value violates unique constraint","hint":"booking already exists"}"""
            )
        )
    }

    @Test
    fun `msg and error fields are used when message is absent`() {
        assertEquals("slot is full", SupabaseClient.serverReason("""{"msg":"slot is full"}"""))
        assertEquals("forbidden", SupabaseClient.serverReason("""{"error":"forbidden"}"""))
    }

    @Test
    fun `a success body has no error reason`() {
        assertNull(SupabaseClient.serverReason("""{"ok":true}"""))
    }

    @Test
    fun `malformed JSON falls back to the raw body capped at 160 characters`() {
        assertEquals("not json", SupabaseClient.serverReason("not json"))
        val long = "x".repeat(400)
        assertEquals(160, SupabaseClient.serverReason(long)!!.length)
    }

    @Test
    fun `newlines in a server message are flattened onto one line`() {
        assertEquals(
            "first line second line",
            SupabaseClient.serverReason("""{"message":"  first line\nsecond line  "}""")
        )
    }

    // ---------------------------------------------- SupabaseAuth.errorMessage

    @Test
    fun `invalid login credentials are explained in plain words`() {
        assertEquals(
            "Wrong email or password.",
            SupabaseAuth.errorMessage(400, """{"msg":"Invalid login credentials"}""")
        )
        assertEquals(
            "Wrong email or password.",
            SupabaseAuth.errorMessage(400, """{"error":"invalid_credentials"}""")
        )
    }

    @Test
    fun `unconfirmed email is explained in plain words`() {
        assertEquals(
            "Email not confirmed. Check your inbox and tap the link, then sign in again.",
            SupabaseAuth.errorMessage(400, """{"msg":"Email not confirmed"}""")
        )
    }

    @Test
    fun `rate limiting is explained by code or by message`() {
        assertEquals(
            "Too many attempts. Wait a minute and try again.",
            SupabaseAuth.errorMessage(429, null)
        )
        assertEquals(
            "Too many attempts. Wait a minute and try again.",
            SupabaseAuth.errorMessage(400, """{"msg":"Request rate limit reached"}""")
        )
    }

    @Test
    fun `already registered is mapped to plain words`() {
        assertEquals(
            "That email is already registered. Sign in instead.",
            SupabaseAuth.errorMessage(422, """{"msg":"User already registered"}""")
        )
    }

    @Test
    fun `a weak_password code maps to the friendly message`() {
        assertEquals(
            "That password is too weak — use at least 6 characters.",
            SupabaseAuth.errorMessage(422, """{"error":"weak_password"}""")
        )
    }

    @Test
    fun `an unrecognised weak-password wording falls back to the server words`() {
        // errorMessage reads msg / error_description / error only, so a
        // human wording that does not contain "weak password" falls through
        // to the HTTP fallback. Reported separately instead of changing
        // production behaviour in a test task.
        assertEquals(
            "Server rejected the request (HTTP 422): Password is too weak",
            SupabaseAuth.errorMessage(422, """{"msg":"Password is too weak"}""")
        )
    }

    @Test
    fun `disabled sign-ups are mapped`() {
        assertEquals(
            "Sign-ups are turned off on this project.",
            SupabaseAuth.errorMessage(422, """{"msg":"Signups not allowed for this instance"}""")
        )
    }

    @Test
    fun `an unknown server message keeps the status code and the server words`() {
        assertEquals(
            "Server rejected the request (HTTP 500): Database error saving new user",
            SupabaseAuth.errorMessage(500, """{"msg":"Database error saving new user"}""")
        )
    }

    @Test
    fun `an empty or malformed auth error body falls back to the status code`() {
        assertEquals("Server rejected the request (HTTP 502).", SupabaseAuth.errorMessage(502, null))
        assertEquals("Server rejected the request (HTTP 400).", SupabaseAuth.errorMessage(400, ""))
        assertEquals("Server rejected the request (HTTP 400).", SupabaseAuth.errorMessage(400, "not json"))
    }

    @Test
    fun `a failed token refresh maps to a readable error`() {
        assertEquals(
            "Server rejected the request (HTTP 400): Invalid Refresh Token: Refresh Token Not Found",
            SupabaseAuth.errorMessage(
                400,
                """{"error":"invalid_grant","error_description":"Invalid Refresh Token: Refresh Token Not Found"}"""
            )
        )
    }

    // ---------------------------------------------- SupabaseAuth.sessionFrom

    @Test
    fun `a complete auth response parses into a session`() {
        val result = SupabaseAuth.sessionFrom(
            """{"access_token":"fake-access-token-for-test","refresh_token":"fake-refresh-token-for-test","user":{"id":"00000000-0000-0000-0000-000000000001"}}"""
        )
        assertNotNull(result)
        assertEquals("00000000-0000-0000-0000-000000000001", result!!.userId)
        assertEquals("fake-access-token-for-test", result.accessToken)
        assertEquals("fake-refresh-token-for-test", result.refreshToken)
        assertNull(SupabaseAuth.lastError)
    }

    @Test
    fun `an empty auth response yields null and a readable error`() {
        assertNull(SupabaseAuth.sessionFrom(null))
        assertEquals("Empty response from Supabase Auth", SupabaseAuth.lastError)
        assertNull(SupabaseAuth.sessionFrom(""))
        assertEquals("Empty response from Supabase Auth", SupabaseAuth.lastError)
    }

    @Test
    fun `a response without tokens asks for email confirmation`() {
        assertNull(
            SupabaseAuth.sessionFrom("""{"user":{"id":"00000000-0000-0000-0000-000000000002"}}""")
        )
        assertEquals(
            "Email confirmation is required — check your inbox before signing in",
            SupabaseAuth.lastError
        )
    }

    @Test
    fun `a response without a user is refused`() {
        assertNull(
            SupabaseAuth.sessionFrom(
                """{"access_token":"fake-access-token-for-test","refresh_token":"fake-refresh-token-for-test"}"""
            )
        )
        assertEquals("Sign-in didn't return an account. Please try again.", SupabaseAuth.lastError)
    }

    @Test
    fun `a malformed auth response yields null without crashing`() {
        assertNull(SupabaseAuth.sessionFrom("not json"))
        assertEquals("Unexpected response from Supabase Auth", SupabaseAuth.lastError)
    }
}
