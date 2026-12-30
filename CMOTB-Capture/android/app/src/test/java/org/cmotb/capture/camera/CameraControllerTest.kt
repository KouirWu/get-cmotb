package org.cmotb.capture.camera

import kotlinx.coroutines.runBlocking
import org.cmotb.capture.core.Clock
import org.cmotb.capture.core.EventLog
import org.cmotb.capture.dataset.DatasetStore
import org.cmotb.capture.dataset.JsonCodec
import org.cmotb.capture.dataset.SwitchEventsFile
import org.cmotb.capture.modality.Modality
import org.cmotb.capture.protocol.VideoCodec
import org.cmotb.capture.recording.RecordingContext
import org.cmotb.capture.recording.RecordingPhase
import org.cmotb.capture.recording.RecordingSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneId

/**
 * Honesty of the modality control layer: the reference camera has no verified programmatic
 * IR-CUT channel, so a click must never look like a command, must never invent an "actual"
 * modality, must never count as a verified switch, and must never disturb recording.
 */
class CameraControllerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class TestClock(var wall: Long = 1_798_556_400_000L, var mono: Long = 50_000L) : Clock {
        override fun wallTimeMs(): Long = wall
        override fun elapsedRealtimeMs(): Long = mono
        override fun zone(): ZoneId = ZoneId.of("Asia/Shanghai")
    }

    /** Test-only fake for exercising the interface's AVAILABLE branch; never shipped in the app. */
    private class FakeAvailableController : CameraController {
        override val id = "fake-available"
        override val displayName = "Fake camera (test only)"
        var requests = 0
        override fun capability(): ModalityCapabilityInfo = ModalityCapabilityInfo(
            capability = ModalityCapability.AVAILABLE,
            reason = "test only",
            mechanism = "TEST",
            verified = true,
        )

        override suspend fun requestModality(requested: Modality): ModalityRequestOutcome {
            requests++
            return ModalityRequestOutcome(
                responseStatus = "OK",
                commandTimestamp = 1_798_556_401_000L,
                commandMonotonicMs = 51_000L,
                responseTimestamp = 1_798_556_401_250L,
                responseMonotonicMs = 51_250L,
                responseLatencyMs = 250.0,
                notes = "fake OK",
            )
        }

        override suspend fun verifyModality(): Boolean? = true
    }

    private fun newSession(dirName: String = "dataset"): Triple<RecordingSession, DatasetStore, TestClock> {
        val clock = TestClock()
        val store = DatasetStore(File(tmp.root, dirName).apply { mkdirs() })
        val log = EventLog(clock)
        val ctx = RecordingContext(
            sequenceId = "CM_000001",
            codec = VideoCodec.H264,
            cameraModel = "CS-C6CN-3B2WFR",
            firmwareVersion = null,
            operatorId = "OP-01",
            cameraIp = "169.254.31.179",
            rtspPort = 554,
            streamProfile = "MAIN",
            streamPath = "/h264_stream",
            recordStartRequestedAtMs = clock.wallTimeMs(),
            targetFps = 15.0,
            previewDecodeErrors = { null },
        )
        val session = RecordingSession(store, ctx, clock, log) { }
        return Triple(session, store, clock)
    }

    @Test
    fun unavailableControllerAdvertisesUnavailableCapability() {
        val cap = UnavailableModalityController().capability()
        assertEquals(ModalityCapability.UNAVAILABLE, cap.capability)
        assertFalse(cap.verified)
        assertEquals("NONE", cap.mechanism)
        assertTrue(cap.reason.contains("未验证"))
        assertTrue(cap.reason.contains("不可用"))
        assertEquals("ezviz-cs-c6cn-unavailable", UnavailableModalityController().id)
    }

    @Test
    fun unavailableControllerNeverClaimsACommandWasSent() = runBlocking {
        val controller = UnavailableModalityController()
        for (modality in listOf(Modality.RGB, Modality.NIR, Modality.AUTO)) {
            val outcome = controller.requestModality(modality)
            assertEquals("NOT_SENT_UNSUPPORTED", outcome.responseStatus)
            assertNull(outcome.commandTimestamp)
            assertNull(outcome.commandMonotonicMs)
            assertNull(outcome.responseTimestamp)
            assertNull(outcome.responseMonotonicMs)
            assertNull(outcome.responseLatencyMs)
            assertTrue(outcome.notes.isNotEmpty())
        }
        assertNull(controller.verifyModality())
    }

    @Test
    fun clickWhileRecordingWritesUnsentUnverifiedEventWithNullCommand() = runBlocking {
        val (session, store, clock) = newSession()
        val controller = UnavailableModalityController()
        val clickWall = clock.wallTimeMs()
        val clickMono = clock.mono
        clock.wall = clickWall + 120
        clock.mono = clickMono + 120
        val outcome = controller.requestModality(Modality.NIR)
        val event = session.addSwitchEvent(Modality.NIR, clickWall, clickMono, outcome)
        assertNotNull(event)
        assertEquals("SW_0001", event!!.eventId)
        assertEquals("MANUAL", event.source)
        assertNull(event.fromModality) // actual modality is unknown → never invented
        assertEquals("NIR", event.requestedModality)
        assertEquals("2026-12-29T15:00:00.000Z", event.userClickTimestamp)
        assertEquals(clickMono, event.userClickMonotonicMs)
        assertNull(event.commandTimestamp)
        assertNull(event.commandMonotonicMs)
        assertNull(event.responseTimestamp)
        assertNull(event.responseMonotonicMs)
        assertNull(event.responseLatencyMs)
        assertEquals("NOT_SENT_UNSUPPORTED", event.responseStatus)
        assertNull(event.videoFrameAtCommand) // no frame written in WAITING_FOR_IDR
        assertNull(event.videoRelativeCommandS)
        assertNull(event.estimatedTransitionStart)
        assertNull(event.estimatedTransitionEnd)
        assertNull(event.actualTransitionStartFrame)
        assertNull(event.actualTransitionEndFrame)
        assertEquals("unverified", event.verificationStatus)
        assertTrue(event.notes.orEmpty().isNotEmpty())
        // Recording is still active and has not been finalized by the modality request.
        assertFalse(session.isFinalized())
        assertEquals(RecordingPhase.WAITING_FOR_IDR, session.phase)
        assertEquals(1, session.lastEventCount())
        assertEquals("NIR", session.currentLastRequested())
        assertEquals(1, session.snapshot().eventCount)

        val file = File(store.datasetDir, "CM_000001/switch_events.json")
        assertTrue(file.isFile)
        val text = file.readText()
        assertTrue(text.contains("\"response_status\": \"NOT_SENT_UNSUPPORTED\""))
        assertTrue(text.contains("\"command_timestamp\": null"))
        assertTrue(text.contains("\"user_click_timestamp\": \"2026-12-29T15:00:00.000Z\""))
        assertTrue(text.contains("\"verification_status\": \"unverified\""))
        val parsed = JsonCodec.decode<SwitchEventsFile>(text)
        assertEquals("1.0", parsed.schemaVersion)
        assertEquals("CM_000001", parsed.sequenceId)
        assertEquals(1, parsed.events.size)
        assertEquals(event, parsed.events[0])
    }

    @Test
    fun repeatedClicksGetIncrementingEventIdsAndPersistBoth() = runBlocking {
        val (session, store, _) = newSession()
        val controller = UnavailableModalityController()
        val out = controller.requestModality(Modality.RGB)
        session.addSwitchEvent(Modality.RGB, 1_798_556_400_000L, 10L, out)
        session.addSwitchEvent(Modality.AUTO, 1_798_556_400_500L, 510L, out)
        session.addSwitchEvent(Modality.NIR, 1_798_556_401_000L, 1010L, out)
        assertEquals(3, session.lastEventCount())
        assertEquals("NIR", session.currentLastRequested())
        val file = File(store.datasetDir, "CM_000001/switch_events.json")
        val parsed = JsonCodec.decode<SwitchEventsFile>(file.readText())
        assertEquals(listOf("SW_0001", "SW_0002", "SW_0003"), parsed.events.map { it.eventId })
        assertEquals(listOf("RGB", "AUTO", "NIR"), parsed.events.map { it.requestedModality })
        assertTrue(parsed.events.all { it.responseStatus == "NOT_SENT_UNSUPPORTED" })
        assertTrue(parsed.events.all { it.commandTimestamp == null })
        assertTrue(parsed.events.all { it.verificationStatus == "unverified" })
        // No verified switch can exist for this device.
        assertEquals(0, parsed.events.count { it.verificationStatus == "verified" })
    }

    @Test
    fun fakeAvailableControllerIsOnlyATestDoubleAndMapsCommandTimestamps() = runBlocking {
        val (session, store, _) = newSession()
        val fake = FakeAvailableController()
        assertEquals(ModalityCapability.AVAILABLE, fake.capability().capability)
        val outcome = fake.requestModality(Modality.NIR)
        assertEquals("OK", outcome.responseStatus)
        assertEquals(1, fake.requests)
        assertEquals(true, fake.verifyModality())
        val event = session.addSwitchEvent(Modality.NIR, 1_798_556_400_500L, 500L, outcome)!!
        // Even when a future controller reports OK, verification defaults to unverified until proven.
        assertEquals("unverified", event.verificationStatus)
        assertEquals("2026-12-29T15:00:01.000Z", event.commandTimestamp)
        assertEquals(250.0, event.responseLatencyMs!!, 0.0)
        val parsed = JsonCodec.decode<SwitchEventsFile>(File(store.datasetDir, "CM_000001/switch_events.json").readText())
        assertEquals("OK", parsed.events[0].responseStatus)
        assertEquals("2026-12-29T15:00:01.250Z", parsed.events[0].responseTimestamp)
    }
}
