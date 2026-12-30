package org.cmotb.capture.core

import android.os.SystemClock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Wall clock + monotonic clock abstraction so recording / timestamp logic can be unit tested
 * without Android framework classes.
 */
interface Clock {
    fun wallTimeMs(): Long
    fun elapsedRealtimeMs(): Long
    fun zone(): ZoneId

    /** Millisecond monotonic clock derived from elapsedRealtimeNanos() as specified by the contract. */
    fun elapsedRealtimeNanosMs(): Long = elapsedRealtimeMs()
}

object AndroidClock : Clock {
    override fun wallTimeMs(): Long = System.currentTimeMillis()
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    override fun elapsedRealtimeNanosMs(): Long = SystemClock.elapsedRealtimeNanos() / 1_000_000L
    override fun zone(): ZoneId = ZoneId.systemDefault()
}

/**
 * ISO-8601 helpers used across all public JSON/CSV/log artifacts.
 * UTC values always carry a trailing `Z` and millisecond precision.
 */
object IsoTime {
    private val UTC_MS: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).withZone(ZoneOffset.UTC)
    private val LOCAL_SEC: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
    private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    fun utc(epochMs: Long): String = UTC_MS.format(Instant.ofEpochMilli(epochMs))

    fun local(epochMs: Long, zone: ZoneId): String =
        LOCAL_SEC.format(Instant.ofEpochMilli(epochMs).atZone(zone))

    fun date(epochMs: Long, zone: ZoneId): String =
        DATE.format(Instant.ofEpochMilli(epochMs).atZone(zone))
}

/** Human readable formatting shared by UI and logs. */
object Fmt {
    fun oneDecimal(value: Double?): String =
        if (value == null || value.isNaN() || value.isInfinite()) "--" else String.format(Locale.US, "%.1f", value)

    fun twoDecimal(value: Double?): String =
        if (value == null || value.isNaN() || value.isInfinite()) "--" else String.format(Locale.US, "%.2f", value)

    fun bytes(value: Long?): String {
        if (value == null) return "--"
        if (value < 1024) return "$value B"
        val kb = value / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun clock(seconds: Double): String {
        val total = seconds.coerceAtLeast(0.0).roundToLong()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }
}
