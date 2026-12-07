package com.thinkofme.feature.wishes

import com.thinkofme.core.model.parsePrice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PriceParsingTest {
    private fun assertPrice(expected: Double, text: String) = assertEquals(text, expected, parsePrice(text)!!, 0.0001)

    @Test
    fun `reads plain and decimal prices`() {
        assertPrice(1299.0, "1299")
        assertPrice(12.5, "12.5")
        assertPrice(12.5, "12,5")
        assertPrice(12.99, "12,99")
    }

    @Test
    fun `treats thousands separators as such`() {
        assertPrice(1299.0, "1,299")
        assertPrice(1299.9, "1,299.90")
        assertPrice(1299.9, "1.299,90")
        assertPrice(1299.9, "1 299,90")
        assertPrice(1299000.0, "1,299,000")
        assertPrice(1299000.0, "1.299.000")
    }

    @Test
    fun `ignores currency signs and spaces`() {
        assertPrice(120.0, "₪120")
        assertPrice(49.9, "$ 49.90")
        assertPrice(120.5, "١٢٠٫٥")
        assertPrice(1200.0, "١٬٢٠٠")
    }

    @Test
    fun `rejects nothing and absurd values`() {
        assertNull(parsePrice(""))
        assertNull(parsePrice("free"))
        assertNull(parsePrice("99999999999"))
    }

    @Test
    fun `reads back what the app formats`() {
        assertPrice(12.5, EditWishViewModel.formatAmount(12.5))
        assertPrice(1299.0, EditWishViewModel.formatAmount(1299.0))
    }
}

class WebLinkTest {
    @Test
    fun `opens web links and completes typed addresses`() {
        assertEquals("https://shop.example/p/1", com.thinkofme.core.model.webLink("https://shop.example/p/1"))
        assertEquals("http://shop.example", com.thinkofme.core.model.webLink(" http://shop.example "))
        assertEquals("https://shop.example/p/1", com.thinkofme.core.model.webLink("shop.example/p/1"))
        assertEquals("https://www.shop.example:8080/x", com.thinkofme.core.model.webLink("www.shop.example:8080/x"))
    }

    @Test
    fun `never opens other schemes or non-addresses`() {
        for (bad in listOf("tel:123", "intent://x#Intent;end", "javascript:alert(1)", "mailto:", "file:///etc", "hello", "", "a b.com", "https://")) {
            assertNull(bad, com.thinkofme.core.model.webLink(bad))
        }
    }
}
