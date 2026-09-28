package com.example.notificationreader2

import java.util.Calendar
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationTimeWindowTest {
    private fun at(hour: Int, minute: Int): Calendar = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    @Test
    fun allDayIsAlwaysActive() {
        val window = NotificationTimeWindow(0, 1440)
        assertTrue(window.containsNow(at(0, 0)))
        assertTrue(window.containsNow(at(23, 59)))
    }

    @Test
    fun normalWindowUsesStartInclusiveEndExclusive() {
        val window = NotificationTimeWindow(9 * 60, 18 * 60)
        assertFalse(window.containsNow(at(8, 59)))
        assertTrue(window.containsNow(at(9, 0)))
        assertFalse(window.containsNow(at(18, 0)))
    }

    @Test
    fun overnightWindowCrossesMidnight() {
        val window = NotificationTimeWindow(22 * 60, 7 * 60)
        assertTrue(window.containsNow(at(23, 30)))
        assertTrue(window.containsNow(at(6, 59)))
        assertFalse(window.containsNow(at(12, 0)))
    }
}
