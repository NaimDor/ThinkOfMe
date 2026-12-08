package com.thinkofme.core.model

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Visibility entry meaning "every circle I am in, now and in the future". */
const val ALL_CIRCLES = "*"

/** The signed-in person. */
data class SessionUser(
    val id: String,
    val displayName: String,
    val email: String?,
    val photoUrl: String?,
)

/** A person you share at least one circle with (or yourself). */
data class Person(
    val id: String,
    val displayName: String,
    val photoUrl: String? = null,
    val hueIndex: Int = 0,
    val aboutMe: AboutMe = AboutMe(),
) {
    val initial: String get() = displayName.trim().firstOrNull()?.uppercase() ?: "?"
}

/** Sizes and preferences that help people pick a gift. */
data class AboutMe(
    val clothingSize: String? = null,
    val shoeSize: String? = null,
    val ringSize: String? = null,
    val favoriteColors: String? = null,
    val allergies: String? = null,
    val dontBuy: String? = null,
) {
    val isEmpty: Boolean
        get() = listOf(clothingSize, shoeSize, ringSize, favoriteColors, allergies, dontBuy).all { it.isNullOrBlank() }
}

enum class CircleKind { PAIR, GROUP }

data class Circle(
    val id: String,
    val name: String,
    val kind: CircleKind,
    val ownerId: String,
    val memberIds: List<String>,
    val adminIds: List<String>,
)

enum class WishKind { PRODUCT, IDEA }

enum class WishStatus { ACTIVE, RECEIVED, ARCHIVED }

/** 1 = nice to have, 2 = would love, 3 = dream gift. */
enum class Priority(val level: Int) {
    NICE(1), LOVE(2), DREAM(3);

    companion object {
        fun of(level: Int): Priority = entries.firstOrNull { it.level == level } ?: LOVE
    }
}

data class Money(val amount: Double, val currency: String)

data class Wish(
    val id: String,
    val ownerId: String,
    val title: String,
    val note: String? = null,
    val urls: List<String> = emptyList(),
    val imageUrls: List<String> = emptyList(),
    val price: Money? = null,
    val store: String? = null,
    val kind: WishKind = WishKind.PRODUCT,
    val priority: Priority = Priority.LOVE,
    val quantity: Int = 1,
    val status: WishStatus = WishStatus.ACTIVE,
    val visibleCircleIds: List<String> = emptyList(),
    val createdAtMillis: Long = 0L,
)

/** The longest text the server accepts for each field (backend/firestore.rules). */
object TextLimits {
    const val NAME = 60
    const val CIRCLE_NAME = 60
    const val WISH_TITLE = 140
    const val STORE = 120
    const val WISH_NOTE = 1000
    const val OCCASION_TITLE = 80
}

/** The first [max] characters, without cutting an emoji in half. Same rule as String.clipped on iOS. */
fun String.clip(max: Int): String {
    if (length <= max) return this
    val end = if (max > 0 && Character.isHighSurrogate(this[max - 1])) max - 1 else max
    return substring(0, end.coerceAtLeast(0))
}

/** Fields the user edits when adding or changing a wish. */
data class WishDraft(
    val title: String = "",
    val note: String = "",
    val url: String = "",
    val imageUrls: List<String> = emptyList(),
    val priceText: String = "",
    val currency: String = "USD",
    val store: String = "",
    val kind: WishKind = WishKind.PRODUCT,
    val priority: Priority = Priority.LOVE,
    val visibleCircleIds: List<String> = emptyList(),
) {
    val isValid: Boolean get() = title.isNotBlank() && title.length <= TextLimits.WISH_TITLE

    /** The typed price as a number, or null when there is none (see [parsePrice]). */
    val priceAmount: Double? get() = parsePrice(priceText)
}

/**
 * Reads a typed price: "1299", "1,299", "1,299.90", "1.299,90", "1 299,90", "₪120", "12,5".
 * With both separators the last one is the decimal point; a lone comma followed by exactly
 * three digits is a thousands separator. Same rules as WishDraft.parsePrice on iOS.
 */
fun parsePrice(text: String): Double? {
    // Any script's digits (e.g. Arabic-Indic ١٢٠) become ASCII; Arabic separators ٫ ٬ too.
    var s = buildString {
        for (ch in text) when {
            ch == '\u066B' -> append('.')
            ch == '\u066C' -> append(',')
            ch == ',' || ch == '.' -> append(ch)
            ch.isDigit() -> append(Character.digit(ch, 10))
        }
    }
    if (s.isEmpty()) return null
    val lastComma = s.lastIndexOf(',')
    val lastDot = s.lastIndexOf('.')
    s = when {
        lastComma >= 0 && lastDot >= 0 ->
            if (lastComma > lastDot) s.replace(".", "").replace(',', '.') else s.replace(",", "")
        lastComma >= 0 ->
            if (s.count { it == ',' } > 1 || s.length - lastComma - 1 == 3) s.replace(",", "") else s.replace(',', '.')
        s.count { it == '.' } > 1 -> s.replace(".", "")
        else -> s
    }
    return s.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 && it < 1e9 }
}

enum class ClaimStatus { RESERVED, PURCHASED }

/** "I'm getting this". Never visible to the wish's owner. */
data class Claim(
    val wishId: String,
    val wishOwnerId: String,
    val claimerId: String,
    val claimerName: String,
    val status: ClaimStatus,
    val quantity: Int = 1,
)

enum class OccasionKind { BIRTHDAY, ANNIVERSARY, HOLIDAY, CUSTOM }

data class Occasion(
    val id: String,
    val ownerId: String,
    val personId: String?,
    val kind: OccasionKind,
    val title: String,
    val month: Int,
    val day: Int,
    val year: Int? = null,
    val yearly: Boolean = true,
    val visibleCircleIds: List<String> = emptyList(),
) {
    /** Next date this occasion lands on, or null for a one-off that has passed. */
    fun nextDate(today: LocalDate): LocalDate? {
        fun on(year: Int): LocalDate {
            val monthLength = java.time.YearMonth.of(year, month).lengthOfMonth()
            return LocalDate.of(year, month, day.coerceAtMost(monthLength))
        }
        if (!yearly) return year?.let { y -> on(y).takeIf { !it.isBefore(today) } }
        val thisYear = on(today.year)
        return if (thisYear.isBefore(today)) on(today.year + 1) else thisYear
    }

    fun daysUntil(today: LocalDate): Long? = nextDate(today)?.let { ChronoUnit.DAYS.between(today, it) }

    /** Age turned on the next occurrence, when the birth year is known. */
    fun turningAge(today: LocalDate): Int? {
        val next = nextDate(today) ?: return null
        return if (kind == OccasionKind.BIRTHDAY && year != null && yearly) next.year - year else null
    }
}

/** An occasion paired with whose it is and when it lands next. */
data class UpcomingOccasion(
    val occasion: Occasion,
    val person: Person?,
    val date: LocalDate,
    val daysUntil: Long,
)

/** Home-screen summary of someone in your circles. */
data class PersonSummary(
    val person: Person,
    val nextOccasion: UpcomingOccasion?,
    val newWishCount: Int,
    val openWishCount: Int,
    val wishCount: Int,
)

/**
 * The web address to open for a wish link, or null when it isn't one. Only http(s) opens (a wish
 * link comes from another person, so no tel:, intent: or other app schemes); a typed address
 * without a scheme ("shop.example/p/1") gets https://. Same rules as webLink on iOS.
 */
fun webLink(raw: String): String? {
    val s = raw.trim()
    if (s.isEmpty() || s.any { it.isWhitespace() }) return null
    val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(s)?.groupValues?.get(1)?.lowercase()
    return when {
        scheme == "http" || scheme == "https" -> s.takeIf { it.length > s.indexOf(':') + 3 }
        scheme != null && s.substringAfter(':').firstOrNull()?.isDigit() != true -> null // another scheme (host:port is fine)
        s.substringBefore('/').contains('.') -> "https://$s"
        else -> null
    }
}
