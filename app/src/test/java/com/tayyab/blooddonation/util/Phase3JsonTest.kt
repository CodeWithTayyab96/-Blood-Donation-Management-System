package com.tayyab.blooddonation.util

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-JVM tests for the Phase 3 PostgREST row parsers in SupabaseClient.
 *
 * These mappers turn a server row into the model the sync layer writes into
 * SQLite. The server can send a JSON null for the nullable columns (camp_date,
 * attended_at, slot_time, created_at, verified_by, verified_at, date) or omit
 * a column entirely; both must come out as the documented empty/null default,
 * never the literal string "null" and never a crash.
 *
 * org.json is the real reference implementation here (the android.jar stub is
 * replaced by the test-only dependency in app/build.gradle.kts).
 */
class Phase3JsonTest {

    @Test
    fun `camp parses every selected column`() {
        val camp = SupabaseClient.campFromJson(
            JSONObject(
                """{"id":7,"name":"City camp","location":"Town Hall","city":"Faisalabad","camp_date":"2026-12-01","organizer":"Red Crescent","created_at":"2026-11-20T09:00:00Z"}"""
            )
        )
        assertEquals(7L, camp.id)
        assertEquals("City camp", camp.name)
        assertEquals("Town Hall", camp.location)
        assertEquals("Faisalabad", camp.city)
        assertEquals("2026-12-01", camp.campDate)
        assertEquals("Red Crescent", camp.organizer)
    }

    @Test
    fun `camp handles missing fields and a null camp_date`() {
        val missing = SupabaseClient.campFromJson(JSONObject("{}"))
        assertEquals(0L, missing.id)
        assertEquals("", missing.name)
        assertEquals("", missing.location)
        assertEquals("", missing.city)
        assertEquals("", missing.campDate)
        assertEquals("", missing.organizer)

        val nullDate = SupabaseClient.campFromJson(JSONObject("""{"id":3,"camp_date":null}"""))
        assertEquals(3L, nullDate.id)
        assertEquals("", nullDate.campDate)
    }

    @Test
    fun `attendance parses its columns and a null attended_at`() {
        val full = SupabaseClient.attendanceFromJson(
            JSONObject("""{"id":11,"camp_id":7,"donor_id":42,"attended_at":"2026-12-01T08:30:00Z","created_at":"2026-12-01T08:31:00Z"}""")
        )
        assertEquals(11L, full.id)
        assertEquals(7L, full.campId)
        assertEquals(42L, full.donorId)
        assertEquals("2026-12-01T08:30:00Z", full.attendedAt)

        val nullTime = SupabaseClient.attendanceFromJson(
            JSONObject("""{"id":11,"camp_id":7,"donor_id":42,"attended_at":null}""")
        )
        assertEquals("", nullTime.attendedAt)

        val missing = SupabaseClient.attendanceFromJson(JSONObject("{}"))
        assertEquals(0L, missing.campId)
        assertEquals(0L, missing.donorId)
        assertEquals("", missing.attendedAt)
    }

    @Test
    fun `slot parses its columns and a null slot_time`() {
        val full = SupabaseClient.slotFromJson(
            JSONObject("""{"id":5,"slot_time":"2026-12-02T10:00:00Z","capacity":12,"booked":4,"note":"Morning drive","created_at":"2026-11-21T12:00:00Z"}""")
        )
        assertEquals(5L, full.id)
        assertEquals("2026-12-02T10:00:00Z", full.slotTime)
        assertEquals(12, full.capacity)
        assertEquals(4, full.booked)
        assertEquals("Morning drive", full.note)

        val nullTime = SupabaseClient.slotFromJson(
            JSONObject("""{"id":5,"slot_time":null,"capacity":12,"booked":4}""")
        )
        assertEquals("", nullTime.slotTime)

        val missing = SupabaseClient.slotFromJson(JSONObject("{}"))
        assertEquals(0L, missing.id)
        assertEquals("", missing.slotTime)
        assertEquals(0, missing.capacity)
        assertEquals(0, missing.booked)
        assertEquals("", missing.note)
    }

    @Test
    fun `booking parses its columns and a null created_at`() {
        val full = SupabaseClient.bookingFromJson(
            JSONObject("""{"id":9,"slot_id":5,"donor_id":42,"created_at":"2026-11-22T14:15:00Z"}""")
        )
        assertEquals(9L, full.id)
        assertEquals(5L, full.slotId)
        assertEquals(42L, full.donorId)
        assertEquals("2026-11-22T14:15:00Z", full.createdAt)

        val nullCreated = SupabaseClient.bookingFromJson(
            JSONObject("""{"id":9,"slot_id":5,"donor_id":42,"created_at":null}""")
        )
        assertEquals("", nullCreated.createdAt)

        val missing = SupabaseClient.bookingFromJson(JSONObject("{}"))
        assertEquals(0L, missing.slotId)
        assertEquals(0L, missing.donorId)
        assertEquals("", missing.createdAt)
    }

    @Test
    fun `verification parses its columns including the verifier and time`() {
        val full = SupabaseClient.verificationFromJson(
            JSONObject("""{"id":2,"donor_id":42,"status":"verified","verified_by":"manager-1","verified_at":"2026-11-23T09:00:00Z","note":"ID checked","created_at":"2026-11-23T09:00:00Z"}""")
        )
        assertEquals(2L, full.id)
        assertEquals(42L, full.donorId)
        assertEquals("verified", full.status)
        assertEquals("manager-1", full.verifiedBy)
        assertEquals("2026-11-23T09:00:00Z", full.verifiedAt)
        assertEquals("ID checked", full.note)
    }

    @Test
    fun `verification keeps verifier and time null when the columns are null or missing`() {
        val nulls = SupabaseClient.verificationFromJson(
            JSONObject("""{"id":2,"donor_id":42,"status":"pending","verified_by":null,"verified_at":null}""")
        )
        assertNull(nulls.verifiedBy)
        assertNull(nulls.verifiedAt)
        assertEquals("pending", nulls.status)
        assertEquals("", nulls.note)

        val missing = SupabaseClient.verificationFromJson(JSONObject("{}"))
        assertEquals(0L, missing.id)
        assertEquals(0L, missing.donorId)
        assertEquals("", missing.status)
        assertNull(missing.verifiedBy)
        assertNull(missing.verifiedAt)
        assertEquals("", missing.note)
    }

    @Test
    fun `movement parses a negative delta and a null date`() {
        val full = SupabaseClient.movementFromJson(
            JSONObject("""{"id":4,"blood_group":"O-","delta":-2,"reason":"fulfilment","date":"2026-12-01","created_at":"2026-12-01T10:00:00Z"}""")
        )
        assertEquals(4L, full.id)
        assertEquals("O-", full.bloodGroup)
        assertEquals(-2, full.delta)
        assertEquals("fulfilment", full.reason)
        assertEquals("2026-12-01", full.date)

        val nullDate = SupabaseClient.movementFromJson(
            JSONObject("""{"blood_group":"A+","delta":3,"reason":"donation","date":null}""")
        )
        assertEquals(3, nullDate.delta)
        assertEquals("", nullDate.date)

        val missing = SupabaseClient.movementFromJson(JSONObject("{}"))
        assertEquals(0, missing.delta)
        assertEquals("", missing.bloodGroup)
        assertEquals("", missing.reason)
        assertEquals("", missing.date)
    }
}
