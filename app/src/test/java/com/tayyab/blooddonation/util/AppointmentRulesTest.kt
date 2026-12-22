package com.tayyab.blooddonation.util

import org.junit.Assert.*
import org.junit.Test

class AppointmentRulesTest {

    @Test
    fun `slot is full at capacity`() {
        assertTrue(AppointmentRules.isFull(3, 3))
        assertFalse(AppointmentRules.isFull(3, 2))
    }

    @Test
    fun `evaluate within capacity and not booked is Ok`() {
        assertSame(AppointmentRules.BookResult.Ok,
            AppointmentRules.evaluate(capacity = 3, booked = 2, alreadyBooked = false))
    }

    @Test
    fun `evaluate at capacity is Full`() {
        assertSame(AppointmentRules.BookResult.Full,
            AppointmentRules.evaluate(capacity = 3, booked = 3, alreadyBooked = false))
    }

    @Test
    fun `evaluate when already booked is Duplicate`() {
        assertSame(AppointmentRules.BookResult.Duplicate,
            AppointmentRules.evaluate(capacity = 5, booked = 0, alreadyBooked = true))
    }

    @Test
    fun `the last seat is still bookable`() {
        assertFalse(AppointmentRules.isFull(1, 0))
        assertSame(AppointmentRules.BookResult.Ok,
            AppointmentRules.evaluate(capacity = 1, booked = 0, alreadyBooked = false))
    }

    @Test
    fun `a slot with zero capacity is Full`() {
        assertTrue(AppointmentRules.isFull(0, 0))
        assertSame(AppointmentRules.BookResult.Full,
            AppointmentRules.evaluate(capacity = 0, booked = 0, alreadyBooked = false))
    }

    @Test
    fun `an overbooked slot is Full and Duplicate still wins`() {
        assertTrue(AppointmentRules.isFull(3, 4))
        assertSame(AppointmentRules.BookResult.Full,
            AppointmentRules.evaluate(capacity = 3, booked = 4, alreadyBooked = false))
        assertSame(AppointmentRules.BookResult.Duplicate,
            AppointmentRules.evaluate(capacity = 3, booked = 4, alreadyBooked = true))
    }

    @Test
    fun `a real inserted row id maps to Ok`() {
        assertSame(AppointmentRules.BookResult.Ok, AppointmentRules.resultForInsert(1))
        assertSame(AppointmentRules.BookResult.Ok, AppointmentRules.resultForInsert(42))
    }

    @Test
    fun `an insert that returned -1 maps to Failed`() {
        assertSame(AppointmentRules.BookResult.Failed, AppointmentRules.resultForInsert(-1))
    }
}
