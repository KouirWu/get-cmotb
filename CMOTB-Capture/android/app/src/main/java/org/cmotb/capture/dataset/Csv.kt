package org.cmotb.capture.dataset

import java.util.Locale

/** RFC 4180 CSV helpers shared by timestamps.csv and dataset_index.csv. */
object Csv {
    fun escape(value: String?): String {
        if (value == null) return ""
        val needsQuote = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        if (!needsQuote) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    fun row(values: List<String?>): String = values.joinToString(",") { escape(it) }

    fun number(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return ""
        val rounded = Math.round(value * 100.0) / 100.0
        return if (rounded == Math.rint(rounded)) rounded.toLong().toString() else rounded.toString()
    }

    /** Parses a full CSV document (handles quoted commas, doubled quotes and embedded newlines). */
    fun parse(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val n = text.length
        var fieldStarted = false
        while (i < n) {
            val c = text[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && text[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(c)
                }
            } else {
                when (c) {
                    '"' -> {
                        inQuotes = true
                        fieldStarted = true
                    }
                    ',' -> {
                        row.add(field.toString())
                        field.setLength(0)
                        fieldStarted = true
                    }
                    '\r' -> {
                        if (i + 1 < n && text[i + 1] == '\n') i++
                        row.add(field.toString())
                        field.setLength(0)
                        rows.add(row)
                        row = ArrayList()
                        fieldStarted = false
                    }
                    '\n' -> {
                        row.add(field.toString())
                        field.setLength(0)
                        rows.add(row)
                        row = ArrayList()
                        fieldStarted = false
                    }
                    else -> {
                        field.append(c)
                        fieldStarted = true
                    }
                }
            }
            i++
        }
        if (fieldStarted || field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            rows.add(row)
        }
        return rows
    }
}

/** One row of timestamps.csv (schema §4). */
data class TimestampRow(
    val frameIndex: Int,
    val sourcePts: Long,
    val sourceDts: String? = null,
    val timeBase: String = "1/90000",
    val relativeTimestamp: Double,
    val receiveMonotonicTimestamp: Long,
    val receiveUtc: String,
    val keyframe: Boolean,
    val auSize: Int,
    val payloadSha256_16: String,
    val anomalyFlag: String = "",
) {
    fun toCsvRow(): String = Csv.row(
        listOf(
            frameIndex.toString(),
            sourcePts.toString(),
            sourceDts ?: "",
            timeBase,
            String.format(Locale.US, "%.6f", relativeTimestamp),
            receiveMonotonicTimestamp.toString(),
            receiveUtc,
            keyframe.toString(),
            auSize.toString(),
            payloadSha256_16,
            anomalyFlag,
        ),
    )

    fun flags(): List<String> = anomalyFlag.split(';').map { it.trim() }.filter { it.isNotEmpty() }

    companion object {
        fun fromValues(v: List<String>): TimestampRow? {
            if (v.size < 11) return null
            return try {
                TimestampRow(
                    frameIndex = v[0].trim().toInt(),
                    sourcePts = v[1].trim().toLong(),
                    sourceDts = v[2].ifBlank { null },
                    timeBase = v[3].trim(),
                    relativeTimestamp = v[4].trim().toDouble(),
                    receiveMonotonicTimestamp = v[5].trim().toLong(),
                    receiveUtc = v[6].trim(),
                    keyframe = v[7].trim().equals("true", ignoreCase = true),
                    auSize = v[8].trim().toInt(),
                    payloadSha256_16 = v[9].trim(),
                    anomalyFlag = v[10].trim(),
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

object TimestampCsv {
    const val FILE_NAME = "timestamps.csv"
    const val HEADER =
        "frame_index,source_pts,source_dts,time_base,relative_timestamp,receive_monotonic_timestamp,receive_utc,keyframe,au_size,payload_sha256_16,anomaly_flag"

    fun relative(sourcePts: Long, firstPts: Long): String =
        String.format(Locale.US, "%.6f", (sourcePts - firstPts) / 90_000.0)

    fun relativeSeconds(sourcePts: Long, firstPts: Long): Double = (sourcePts - firstPts) / 90_000.0

    fun buildRow(
        frameIndex: Int,
        sourcePts: Long,
        firstPts: Long,
        receiveMonotonicMs: Long,
        receiveUtc: String,
        keyframe: Boolean,
        auSize: Int,
        payloadSha256_16: String,
        anomalyFlag: String,
    ): TimestampRow = TimestampRow(
        frameIndex = frameIndex,
        sourcePts = sourcePts,
        sourceDts = null,
        timeBase = "1/90000",
        relativeTimestamp = relativeSeconds(sourcePts, firstPts),
        receiveMonotonicTimestamp = receiveMonotonicMs,
        receiveUtc = receiveUtc,
        keyframe = keyframe,
        auSize = auSize,
        payloadSha256_16 = payloadSha256_16,
        anomalyFlag = anomalyFlag,
    )

    /** Returns data rows (header skipped); malformed rows are dropped but reported via [badLines]. */
    fun parse(text: String, badLines: MutableList<Int>? = null): List<TimestampRow> {
        val rows = Csv.parse(text)
        val out = ArrayList<TimestampRow>()
        rows.forEachIndexed { index, v ->
            if (index == 0 && v.isNotEmpty() && v[0].trim() == "frame_index") return@forEachIndexed
            if (v.size == 1 && v[0].isBlank()) return@forEachIndexed
            val row = TimestampRow.fromValues(v)
            if (row == null) badLines?.add(index + 1) else out.add(row)
        }
        return out
    }
}

object DatasetIndexCsv {
    const val FILE_NAME = "dataset_index.csv"
    const val HEADER =
        "sequence_id,captured_at_utc,camera_model,resolution,video_codec,duration_s,actual_average_fps,total_frames,switch_count,verified_switch_count,target_category,scene_type,capture_method,data_quality_status"

    fun render(rows: List<DatasetIndexRow>): String {
        val sb = StringBuilder()
        sb.append(HEADER).append('\n')
        rows.sortedBy { it.sequenceId }.forEach { sb.append(Csv.row(it.toValues())).append('\n') }
        return sb.toString()
    }
}
