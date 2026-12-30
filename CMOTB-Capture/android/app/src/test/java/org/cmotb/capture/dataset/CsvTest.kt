package org.cmotb.capture.dataset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** RFC 4180 CSV escaping + timestamps.csv / dataset_index.csv row formats (data-format §4, §8). */
class CsvTest {

    @Test
    fun escapeLeavesPlainTextAlone() {
        assertEquals("hello", Csv.escape("hello"))
        assertEquals("", Csv.escape(""))
        assertEquals("", Csv.escape(null))
        assertEquals("CM_000001", Csv.escape("CM_000001"))
        assertEquals("42.5", Csv.escape("42.5"))
    }

    @Test
    fun escapeQuotesCommasAndNewlines() {
        assertEquals("\"a,b\"", Csv.escape("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", Csv.escape("say \"hi\""))
        assertEquals("\"line1\nline2\"", Csv.escape("line1\nline2"))
        assertEquals("\"line1\r\nline2\"", Csv.escape("line1\r\nline2"))
        assertEquals("\"a,b\"\"c\"\"\nd\"", Csv.escape("a,b\"c\"\nd"))
    }

    @Test
    fun rowEscapesEachValueAndKeepsEmptyColumns() {
        val row = Csv.row(listOf("CM_000001", null, "a,b", "x\"y", "", "z"))
        assertEquals("CM_000001,,\"a,b\",\"x\"\"y\",,z", row)
        assertEquals(6, Csv.parse(row)[0].size)
    }

    @Test
    fun numberFormattingDropsNoiseAndTrailingZero() {
        assertEquals("1", Csv.number(1.0))
        assertEquals("1.5", Csv.number(1.5))
        assertEquals("1.23", Csv.number(1.23456))
        assertEquals("15", Csv.number(14.999))
        assertEquals("0", Csv.number(0.0))
        assertEquals("-2.25", Csv.number(-2.25))
        assertEquals("", Csv.number(Double.NaN))
        assertEquals("", Csv.number(Double.POSITIVE_INFINITY))
    }

    @Test
    fun parseHandlesQuotedCommasQuotesAndNewlines() {
        val text = "a,\"b,c\",\"d\"\"e\"\n\"multi\nline\",x,y\r\nlast,row,1\n"
        val rows = Csv.parse(text)
        assertEquals(3, rows.size)
        assertEquals(listOf("a", "b,c", "d\"e"), rows[0])
        assertEquals(listOf("multi\nline", "x", "y"), rows[1])
        assertEquals(listOf("last", "row", "1"), rows[2])
    }

    @Test
    fun parseKeepsEmptyFieldsAndEmptyDocument() {
        assertEquals(listOf(listOf("", "", "")), Csv.parse(",,\n"))
        assertTrue(Csv.parse("").isEmpty())
        assertEquals(listOf(listOf("")), Csv.parse("\n"))
        assertEquals(listOf("a", "", "c"), Csv.parse("a,,c")[0])
    }

    @Test
    fun timestampHeaderMatchesContractExactly() {
        assertEquals(
            "frame_index,source_pts,source_dts,time_base,relative_timestamp," +
                "receive_monotonic_timestamp,receive_utc,keyframe,au_size,payload_sha256_16,anomaly_flag",
            TimestampCsv.HEADER,
        )
        assertEquals(11, TimestampCsv.HEADER.split(',').size)
    }

    @Test
    fun relativeTimestampIsSixDecimalSeconds() {
        assertEquals("0.000000", TimestampCsv.relative(900_000L, 900_000L))
        assertEquals("1.000000", TimestampCsv.relative(990_000L, 900_000L))
        assertEquals("0.500000", TimestampCsv.relative(945_000L, 900_000L))
        assertEquals("0.011111", TimestampCsv.relative(1000L, 0L))
        assertEquals(2.5, TimestampCsv.relativeSeconds(225_000L, 0L), 0.0)
    }

    @Test
    fun buildRowProducesContractColumnsInOrder() {
        val row = TimestampCsv.buildRow(
            frameIndex = 0,
            sourcePts = 900_000L,
            firstPts = 900_000L,
            receiveMonotonicMs = 123_456L,
            receiveUtc = "2026-12-29T15:00:00.123Z",
            keyframe = true,
            auSize = 5123,
            payloadSha256_16 = "0123456789abcdef",
            anomalyFlag = "",
        )
        assertEquals(
            "0,900000,,1/90000,0.000000,123456,2026-12-29T15:00:00.123Z,true,5123,0123456789abcdef,",
            row.toCsvRow(),
        )
        val cells = Csv.parse(row.toCsvRow())[0]
        assertEquals(11, cells.size)
        assertEquals("", cells[2]) // source_dts is empty
        assertEquals("1/90000", cells[3])
        assertTrue(row.flags().isEmpty())
    }

    @Test
    fun anomalyFlagsAreSemicolonSeparatedAndRoundTrip() {
        val row = TimestampRow(
            frameIndex = 7,
            sourcePts = 1_500_000L,
            relativeTimestamp = 6.666667,
            receiveMonotonicTimestamp = 9999L,
            receiveUtc = "2026-12-29T15:00:06.667Z",
            keyframe = false,
            auSize = 1000,
            payloadSha256_16 = "abcdef0123456789",
            anomalyFlag = "pts_gap;receive_gap;rtp_sequence_gap",
        )
        assertEquals(listOf("pts_gap", "receive_gap", "rtp_sequence_gap"), row.flags())
        val csv = row.toCsvRow()
        assertTrue(csv.endsWith(",pts_gap;receive_gap;rtp_sequence_gap"))
        val parsed = TimestampRow.fromValues(Csv.parse(csv)[0])
        assertNotNull(parsed)
        assertEquals(row, parsed)
    }

    @Test
    fun timestampCsvParseSkipsHeaderAndReportsBadLines() {
        val good = TimestampCsv.buildRow(0, 1000, 1000, 50, "2026-12-29T15:00:00.000Z", true, 10, "aaaaaaaaaaaaaaaa", "")
            .toCsvRow()
        val bad = "not,a,valid,row"
        val text = TimestampCsv.HEADER + "\n" + good + "\n" + bad + "\n\n"
        val badLines = ArrayList<Int>()
        val rows = TimestampCsv.parse(text, badLines)
        assertEquals(1, rows.size)
        assertEquals(0, rows[0].frameIndex)
        assertEquals(listOf(3), badLines)
    }

    @Test
    fun fromValuesRejectsShortMalformedRows() {
        assertNull(TimestampRow.fromValues(listOf("1", "2", "3")))
        assertNull(TimestampRow.fromValues(List(11) { "x" }))
        val row = TimestampRow.fromValues(
            listOf("3", "270000", "", "1/90000", "3.000000", "42", "2026-12-29T15:00:03.000Z", "false", "9", "0123456789abcdef", "pts_gap"),
        )
        assertNotNull(row)
        assertEquals(3, row!!.frameIndex)
        assertEquals(270_000L, row.sourcePts)
        assertNull(row.sourceDts)
        assertFalse(row.keyframe)
        assertEquals(listOf("pts_gap"), row.flags())
    }

    @Test
    fun datasetIndexHeaderMatchesContractExactly() {
        assertEquals(
            "sequence_id,captured_at_utc,camera_model,resolution,video_codec,duration_s," +
                "actual_average_fps,total_frames,switch_count,verified_switch_count," +
                "target_category,scene_type,capture_method,data_quality_status",
            DatasetIndexCsv.HEADER,
        )
        assertEquals(14, DatasetIndexCsv.HEADER.split(',').size)
    }

    @Test
    fun datasetIndexRowFromMetadataMapsAllColumns() {
        val meta = CaptureMetadata(
            sequenceId = "CM_000003",
            capturedAtUtc = "2026-12-29T15:00:00.000Z",
            cameraModel = "CS-C6CN-3B2WFR",
            resolution = "1920x1080",
            videoCodec = "H.264",
            durationS = 12.3456,
            actualAverageFps = 14.9912,
            totalFrames = 185,
            switchCount = 2,
            verifiedSwitchCount = 0,
            targetCategory = "person, near",
            sceneType = "indoor \"lab\"",
            captureMethod = "MANUAL",
            dataQualityStatus = "needs_check",
        )
        val row = DatasetIndexRow.fromMetadata(meta)
        val values = row.toValues()
        assertEquals(14, values.size)
        assertEquals("CM_000003", values[0])
        assertEquals("12.35", values[5])
        assertEquals("14.99", values[6])
        assertEquals("185", values[7])
        assertEquals("0", values[9])
        val rendered = DatasetIndexCsv.render(listOf(row))
        val lines = rendered.trimEnd('\n').split('\n')
        assertEquals(2, lines.size)
        assertEquals(DatasetIndexCsv.HEADER, lines[0])
        val cells = Csv.parse(lines[1])[0]
        assertEquals("person, near", cells[10])
        assertEquals("indoor \"lab\"", cells[11])
        assertEquals("needs_check", cells[13])
    }

    @Test
    fun datasetIndexRenderSortsBySequenceIdAndEmitsEmptyForNulls() {
        fun meta(id: String, category: String = "") = CaptureMetadata(
            sequenceId = id,
            cameraModel = null,
            durationS = null,
            targetCategory = category,
            dataQualityStatus = "ok",
        )
        val text = DatasetIndexCsv.render(
            listOf(meta("CM_000010"), meta("CM_000002", "cat,1"), meta("CM_000007")).map { DatasetIndexRow.fromMetadata(it) },
        )
        val rows = Csv.parse(text)
        assertEquals(4, rows.size)
        assertEquals("CM_000002", rows[1][0])
        assertEquals("CM_000007", rows[2][0])
        assertEquals("CM_000010", rows[3][0])
        // Nulls become empty columns, never "null".
        assertEquals("", rows[3][5])
        assertFalse(text.contains("null"))
        assertEquals("cat,1", rows[1][10])
    }

    @Test
    fun csvRoundTripEscapesDataThatLooksLikeCsv() {
        val tricky = "a,\"b\"\nc\r\n"
        assertEquals(tricky, Csv.parse(Csv.row(listOf(tricky)))[0][0])
    }
}
