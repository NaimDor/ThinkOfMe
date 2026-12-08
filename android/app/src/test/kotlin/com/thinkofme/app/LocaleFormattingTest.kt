package com.thinkofme.app

import com.thinkofme.core.ui.formatLocalized
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.Locale

/** Dates read the way each language writes them (the screens use longDate and shortDate). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocaleFormattingTest {
    private val date = LocalDate.of(2026, 11, 28)
    private fun long(locale: Locale) = date.formatLocalized("EEEEdMMMM", "EEEE, d MMMM", locale)
    private fun short(locale: Locale) = date.formatLocalized("dMMM", "d MMM", locale)

    @Test fun `US English puts the month first`() {
        assertEquals("Saturday, November 28", long(Locale.US))
        assertEquals("Nov 28", short(Locale.US))
    }

    @Test fun `British English puts the day first`() {
        assertTrue(long(Locale.UK), long(Locale.UK).endsWith("28 November"))
    }

    @Test fun `Hebrew dates take the month prefix`() {
        assertTrue(long(Locale.forLanguageTag("he")), long(Locale.forLanguageTag("he")).contains("28 בנובמבר"))
    }

    @Test fun `Arabic dates use the same digits as the app's counts`() {
        val arabic = Locale.forLanguageTag("ar")
        val day = String.format(arabic, "%d", 28)
        assertTrue(long(arabic), long(arabic).contains(day))
        assertTrue(short(arabic), short(arabic).contains(day))
    }

    @Test fun `Russian keeps the month's date form`() {
        assertTrue(long(Locale.forLanguageTag("ru")), long(Locale.forLanguageTag("ru")).contains("28 ноября"))
    }
}
