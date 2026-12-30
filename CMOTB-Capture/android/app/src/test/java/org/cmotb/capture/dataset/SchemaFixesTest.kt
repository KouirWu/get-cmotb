package org.cmotb.capture.dataset

import org.cmotb.capture.protocol.VideoCodec
import org.cmotb.capture.recording.RecordingContext
import org.cmotb.capture.recording.RecordingMath
import org.cmotb.capture.recording.operatorAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Regression tests for the 5 schema errors reported by validate_dataset.py --strict on the first
 * real-phone mock recording (.toolchain/phone-run1/CM_000001, build 40AE):
 *
 *  1-3) metadata.json `target_category` / `scene_type` / `lighting_environment` were JSON null;
 *       the contract allows an empty string but requires a string (never null, never fabricated).
 *  4-5) switch_events[].video_relative_command_s was rounded to 2 dp (5.27 / 7.93) while
 *       timestamps.csv carries 6 dp (5.266667 / 7.933333) -> E_EVENT_COMMAND_FRAME_MISMATCH
 *       (validator tolerance 0.002 s). Events now use the same 6-dp rounding as the CSV cell.
 */
class SchemaFixesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---- 1) annotation fields are always strings -------------------------------------------

    @Test
    fun metadataAnnotationFieldsDefaultToEmptyStrings() {
        val m = CaptureMetadata(sequenceId = "CM_000001")
        assertEquals("", m.targetCategory)
        assertEquals("", m.sceneType)
        assertEquals("", m.lightingEnvironment)
    }

    @Test
    fun blankOperatorAnnotationsBecomeEmptyStringNeverNull() {
        val ctx = RecordingContext(
            sequenceId = "CM_000001",
            codec = VideoCodec.H264,
            cameraModel = null,
            firmwareVersion = null,
            operatorId = "op01",
            cameraIp = "169.254.31.179",
            rtspPort = 554,
            streamProfile = "MAIN",
            streamPath = "/h264_stream",
            targetCategory = operatorAnnotation("   "),
            sceneType = operatorAnnotation(""),
            lightingEnvironment = operatorAnnotation("  night_ir  "),
            recordStartRequestedAtMs = 0L,
        )
        assertEquals("", ctx.targetCategory)
        assertEquals("", ctx.sceneType)
        assertEquals("night_ir", ctx.lightingEnvironment)
    }

    @Test
    fun metadataSerializesBlankAnnotationsAsEmptyStringsNotNull() {
        val m = CaptureMetadata(sequenceId = "CM_000001")
        val text = JsonCodec.encode(m)
        assertTrue(text.contains("\"target_category\": \"\""))
        assertTrue(text.contains("\"scene_type\": \"\""))
        assertTrue(text.contains("\"lighting_environment\": \"\""))
        assertFalse(text.contains("\"target_category\": null"))
        assertFalse(text.contains("\"scene_type\": null"))
        assertFalse(text.contains("\"lighting_environment\": null"))
        val decoded = JsonCodec.decode<CaptureMetadata>(text)
        assertEquals("", decoded.targetCategory)
        assertEquals("", decoded.sceneType)
        assertEquals("", decoded.lightingEnvironment)
        assertEquals(m, decoded)
    }

    @Test
    fun legacyNullAnnotationsDecodeToEmptyStrings() {
        // metadata.json written by build 40AE (phone-run1) had JSON null for the three fields.
        // coerceInputValues turns null into the "" default so existing datasets stay readable.
        val legacy = """
            {
              "schema_version": "1.0",
              "sequence_id": "CM_000001",
              "target_category": null,
              "scene_type": null,
              "lighting_environment": null,
              "operator_id": "op01",
              "data_quality_status": "ok"
            }
        """.trimIndent()
        val m = JsonCodec.decode<CaptureMetadata>(legacy)
        assertEquals("CM_000001", m.sequenceId)
        assertEquals("", m.targetCategory)
        assertEquals("", m.sceneType)
        assertEquals("", m.lightingEnvironment)
        assertEquals("op01", m.operatorId)
    }

    @Test
    fun datasetStoreEmptyAnnotationEditWritesEmptyStringsNotNull() {
        val dir = File(tmp.root, "dataset").also { it.mkdirs() }
        val store = DatasetStore(dir)
        val seqDir = File(dir, "CM_000001").also { it.mkdirs() }
        DatasetStore.writeAtomic(
            File(seqDir, DatasetStore.METADATA_FILE),
            JsonCodec.encode(
                CaptureMetadata(
                    sequenceId = "CM_000001",
                    capturedAtUtc = "2026-12-29T16:13:02.873Z",
                    cameraModel = "EZVIZ CS-C6CN-3B2WFR",
                    targetCategory = "old",
                    sceneType = "old scene",
                    dataQualityStatus = "ok",
                ),
            ),
        )
        val updated = store.updateAnnotation("CM_000001", "   ", "")
        assertNotNull(updated)
        assertEquals("", updated!!.targetCategory)
        assertEquals("", updated.sceneType)
        val raw = File(seqDir, DatasetStore.METADATA_FILE).readText()
        assertTrue(raw.contains("\"target_category\": \"\""))
        assertTrue(raw.contains("\"scene_type\": \"\""))
        assertFalse(raw.contains("\"target_category\": null"))
        assertFalse(raw.contains("\"scene_type\": null"))
        // dataset_index.csv carries empty cells, not "null".
        val index = File(dir, DatasetIndexCsv.FILE_NAME).readText()
        assertFalse(index.contains("null"))
        val row = Csv.parse(index)[1]
        assertEquals("", row[10])
        assertEquals("", row[11])
    }

    @Test
    fun metadataAnnotationEditTrimsValuesAndRebuildsIndex() {
        val dir = File(tmp.root, "dataset").also { it.mkdirs() }
        val store = DatasetStore(dir)
        val seqDir = File(dir, "CM_000001").also { it.mkdirs() }
        DatasetStore.writeAtomic(
            File(seqDir, DatasetStore.METADATA_FILE),
            JsonCodec.encode(CaptureMetadata(sequenceId = "CM_000001")),
        )
        val updated = store.updateAnnotation("CM_000001", "  car  ", " outdoor, night ")
        assertEquals("car", updated!!.targetCategory)
        assertEquals("outdoor, night", updated.sceneType)
        val row = Csv.parse(File(dir, DatasetIndexCsv.FILE_NAME).readText())[1]
        assertEquals("car", row[10])
        assertEquals("outdoor, night", row[11])
    }

    // ---- 2) event relative time equals the CSV cell value ------------------------------------

    // Real values from .toolchain/phone-run1/CM_000001 (first_pts = 2226000, 90 kHz).
    private val firstPts = 2_226_000L
    private val frame79Pts = 2_700_000L
    private val frame99Pts = 2_820_000L
    private val frame119Pts = 2_940_000L

    @Test
    fun eventRelativeSecondsMatchesCsvForRealRunFrames() {
        assertEquals("5.266667", TimestampCsv.relative(frame79Pts, firstPts))
        assertEquals("6.600000", TimestampCsv.relative(frame99Pts, firstPts))
        assertEquals("7.933333", TimestampCsv.relative(frame119Pts, firstPts))

        assertEquals(5.266667, RecordingMath.relativeSeconds6(frame79Pts, firstPts), 0.0)
        assertEquals(6.6, RecordingMath.relativeSeconds6(frame99Pts, firstPts), 0.0)
        assertEquals(7.933333, RecordingMath.relativeSeconds6(frame119Pts, firstPts), 0.0)

        // Exactly the CSV value (0 difference), far inside the validator's 0.002 s tolerance.
        for (pts in listOf(frame79Pts, frame99Pts, frame119Pts)) {
            val csvValue = TimestampCsv.relative(pts, firstPts).toDouble()
            val eventValue = RecordingMath.relativeSeconds6(pts, firstPts)
            assertEquals(csvValue, eventValue, 0.0)
            assertTrue(abs(eventValue - csvValue) < 0.002)
        }
    }

    @Test
    fun oldTwoDecimalRoundingWouldHaveFailedTheValidator() {
        // 474000 / 90000 = 5.266666...; 2-dp rounding gave 5.27, 0.003333 s from the CSV value.
        val exact = (frame79Pts - firstPts) / 90_000.0
        val oldValue = RecordingMath.round2(exact)
        val csvValue = TimestampCsv.relative(frame79Pts, firstPts).toDouble()
        assertEquals(5.27, oldValue, 0.0)
        assertTrue("old value should violate 0.002 s tolerance", abs(oldValue - csvValue) > 0.002)
        // The fixed helper has zero difference.
        assertEquals(0.0, abs(RecordingMath.relativeSeconds6(frame79Pts, firstPts) - csvValue), 0.0)
    }

    @Test
    fun eventRelativeSecondsMatchesCsvRoundingAcrossManyPts() {
        // Same %.6f rounding as TimestampRow.toCsvRow() for arbitrary pts (and large 90 kHz values).
        var diffCount = 0
        for (first in listOf(0L, 2_226_000L, 90_000L, 123_456_789L)) {
            for (delta in 0L..18_000L step 7L) {
                val pts = first + delta
                val csvValue = String.format(Locale.US, "%.6f", (pts - first) / 90_000.0).toDouble()
                val eventValue = RecordingMath.relativeSeconds6(pts, first)
                if (csvValue != eventValue) diffCount++
                assertEquals("pts=$pts first=$first", csvValue, eventValue, 0.0)
            }
        }
        assertEquals(0, diffCount)
    }

    @Test
    fun switchEventJsonCarriesSixDecimalRelativeSeconds() {
        val event = SwitchEvent(
            eventId = "SW_0001",
            source = "MANUAL",
            requestedModality = "NIR",
            userClickTimestamp = "2026-12-29T16:13:08.132Z",
            userClickMonotonicMs = 1_710_000L,
            responseStatus = "NOT_SENT_UNSUPPORTED",
            videoFrameAtCommand = 79,
            videoRelativeCommandS = RecordingMath.relativeSeconds6(frame79Pts, firstPts),
            verificationStatus = "unverified",
        )
        val text = JsonCodec.encode(SwitchEventsFile(sequenceId = "CM_000001", events = listOf(event)))
        assertTrue("event JSON must carry 6-dp relative seconds: $text", text.contains("5.266667"))
        val back = JsonCodec.decode<SwitchEventsFile>(text)
        assertEquals(79, back.events[0].videoFrameAtCommand)
        assertEquals(5.266667, back.events[0].videoRelativeCommandS!!, 0.0)
        val csvValue = TimestampCsv.relative(frame79Pts, firstPts).toDouble()
        assertEquals(csvValue, back.events[0].videoRelativeCommandS!!, 0.0)
    }

    @Test
    fun switchEventWithoutFrameKeepsRelativeSecondsNull() {
        val event = SwitchEvent(
            eventId = "SW_0001",
            requestedModality = "RGB",
            responseStatus = "NOT_SENT_UNSUPPORTED",
        )
        assertNull(event.videoFrameAtCommand)
        assertNull(event.videoRelativeCommandS)
        val text = JsonCodec.encode(SwitchEventsFile(sequenceId = "CM_000001", events = listOf(event)))
        assertTrue(text.contains("\"video_relative_command_s\": null"))
    }
}
