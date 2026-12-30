package org.cmotb.capture.dataset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/** Dataset layout: sequence ids, path safety, index rebuild, edit/delete/zip/recovery (schema §1, §8). */
class DatasetStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(): DatasetStore {
        val dir = File(tmp.root, "dataset")
        dir.mkdirs()
        return DatasetStore(dir)
    }

    private fun meta(id: String, category: String = "person", scene: String = "indoor", quality: String = "ok") = CaptureMetadata(
        sequenceId = id,
        capturedAtUtc = "2026-12-29T15:00:00.000Z",
        cameraModel = "CS-C6CN-3B2WFR",
        resolution = "1920x1080",
        videoCodec = "H.264",
        durationS = 30.0,
        actualAverageFps = 15.0,
        totalFrames = 450,
        targetCategory = category,
        sceneType = scene,
        dataQualityStatus = quality,
    )

    private fun writeSeq(store: DatasetStore, id: String, metadata: CaptureMetadata = meta(id), videoBytes: Int = 16): File {
        val dir = File(store.datasetDir, id)
        dir.mkdirs()
        DatasetStore.writeAtomic(File(dir, DatasetStore.METADATA_FILE), JsonCodec.encode(metadata))
        if (videoBytes > 0) File(dir, DatasetStore.VIDEO_FILE).writeBytes(ByteArray(videoBytes) { 7 })
        return dir
    }

    @Test
    fun sequenceIdsAreZeroPaddedSixDigits() {
        assertEquals("CM_000001", DatasetPaths.sequenceId(1))
        assertEquals("CM_000042", DatasetPaths.sequenceId(42))
        assertEquals("CM_1234567", DatasetPaths.sequenceId(1234567))
        assertEquals(42, DatasetPaths.parseSequenceNumber("CM_000042"))
        assertNull(DatasetPaths.parseSequenceNumber("CM_42"))
        assertNull(DatasetPaths.parseSequenceNumber("CM_0000042"))
        assertNull(DatasetPaths.parseSequenceNumber("cm_000042"))
        assertNull(DatasetPaths.parseSequenceNumber("CM_00000x"))
        assertNull(DatasetPaths.parseSequenceNumber("../CM_000042"))
    }

    @Test
    fun safeChildRejectsTraversalSeparatorsAndDotNames() {
        val base = tmp.newFolder("base")
        assertNull(DatasetPaths.safeChild(base, ""))
        assertNull(DatasetPaths.safeChild(base, "."))
        assertNull(DatasetPaths.safeChild(base, ".."))
        assertNull(DatasetPaths.safeChild(base, "a/b"))
        assertNull(DatasetPaths.safeChild(base, "a\\b"))
        assertNull(DatasetPaths.safeChild(base, "../outside"))
        val ok = DatasetPaths.safeChild(base, "CM_000001")
        assertNotNull(ok)
        assertEquals(base.canonicalFile, ok!!.parentFile)
        assertEquals("CM_000001", ok.name)
    }

    @Test
    fun nextSequenceIdUsesMaxOfExistingDirectoriesAndHighWaterMark() {
        val store = store()
        assertEquals("CM_000001", store.nextSequenceId())
        File(store.datasetDir, "CM_000002").mkdirs()
        File(store.datasetDir, "CM_000009").mkdirs()
        File(store.datasetDir, "not-a-sequence").mkdirs()
        assertEquals("CM_000010", store.nextSequenceId())
        assertEquals("CM_000011", store.nextSequenceId(highWaterMark = 10))
        assertEquals("CM_000010", store.nextSequenceId(highWaterMark = 3))
        // A deleted highest directory is still remembered through the caller's high-water mark.
        File(store.datasetDir, "CM_000009").deleteRecursively()
        assertEquals("CM_000003", store.nextSequenceId())
        assertEquals("CM_000009", store.nextSequenceId(highWaterMark = 8))
    }

    @Test
    fun nextSequenceIdNeverReusesAnExistingDirectory() {
        val store = store()
        File(store.datasetDir, "CM_000001").mkdirs()
        val next = store.nextSequenceId(highWaterMark = 0)
        assertEquals("CM_000002", next)
        File(store.datasetDir, next).mkdirs()
        assertEquals("CM_000003", store.nextSequenceId())
    }

    @Test
    fun scanListsSequencesWithMetadataAndJournalFlag() {
        val store = store()
        val dir2 = writeSeq(store, "CM_000002")
        writeSeq(store, "CM_000001")
        File(dir2, DatasetStore.JOURNAL_FILE).writeText("{}")
        File(store.datasetDir, "other-folder").mkdirs()
        val scanned = store.scan()
        assertEquals(listOf("CM_000001", "CM_000002"), scanned.map { it.sequenceId })
        assertEquals("person", scanned[0].metadata?.targetCategory)
        assertFalse(scanned[0].hasJournal)
        assertTrue(scanned[1].hasJournal)
        assertTrue(scanned[0].hasVideo)
        assertEquals(16L + File(scanned[0].dir, DatasetStore.METADATA_FILE).length(), scanned[0].totalBytes)
    }

    @Test
    fun rebuildIndexWritesSortedRowsAndSkipsCorruptMetadata() {
        val store = store()
        writeSeq(store, "CM_000003", meta("CM_000003", category = "a,b"))
        writeSeq(store, "CM_000001", meta("CM_000001", category = "x"))
        val broken = File(store.datasetDir, "CM_000002")
        broken.mkdirs()
        File(broken, DatasetStore.METADATA_FILE).writeText("{ not valid json")
        val rows = store.rebuildIndex()
        assertEquals(listOf("CM_000001", "CM_000003"), rows.map { it.sequenceId })
        val index = File(store.datasetDir, DatasetIndexCsv.FILE_NAME)
        assertTrue(index.isFile)
        val text = index.readText(StandardCharsets.UTF_8)
        assertTrue(text.startsWith(DatasetIndexCsv.HEADER + "\n"))
        val parsed = Csv.parse(text)
        assertEquals(3, parsed.size)
        assertEquals(listOf("CM_000001", "CM_000003"), parsed.drop(1).map { it[0] })
        assertEquals("a,b", parsed[2][10])
    }

    @Test
    fun rebuildIndexIsEmptyHeaderWhenNoSequences() {
        val store = store()
        store.rebuildIndex()
        val text = File(store.datasetDir, DatasetIndexCsv.FILE_NAME).readText(StandardCharsets.UTF_8)
        assertEquals(DatasetIndexCsv.HEADER + "\n", text)
    }

    @Test
    fun updateAnnotationChangesMetadataAndIndexOnly() {
        val store = store()
        writeSeq(store, "CM_000001", meta("CM_000001", category = "old", scene = "old scene"))
        writeSeq(store, "CM_000002", meta("CM_000002", category = "keep", scene = "keep scene"))
        val updated = store.updateAnnotation("CM_000001", "new, category", "new \"scene\"")
        assertNotNull(updated)
        assertEquals("new, category", updated!!.targetCategory)
        assertEquals("new \"scene\"", updated.sceneType)
        assertEquals("CS-C6CN-3B2WFR", updated.cameraModel)
        assertEquals(450, updated.totalFrames)
        val reread = store.readMetadata(store.find("CM_000001")!!)!!
        assertEquals("new, category", reread.targetCategory)
        val index = Csv.parse(File(store.datasetDir, DatasetIndexCsv.FILE_NAME).readText(StandardCharsets.UTF_8))
        assertEquals("new, category", index[1][10])
        assertEquals("new \"scene\"", index[1][11])
        assertEquals("keep", index[2][10])
    }

    @Test
    fun updateAnnotationRejectsMissingInvalidAndCorruptMetadata() {
        val store = store()
        writeSeq(store, "CM_000001")
        assertNull(store.updateAnnotation("CM_000099", "x", "y"))
        assertNull(store.updateAnnotation("../CM_000001", "x", "y"))
        val broken = File(store.datasetDir, "CM_000002")
        broken.mkdirs()
        File(broken, DatasetStore.METADATA_FILE).writeText("garbage")
        assertNull(store.updateAnnotation("CM_000002", "x", "y"))
    }

    @Test
    fun deleteRemovesDirectoryAndRebuildsIndex() {
        val store = store()
        writeSeq(store, "CM_000001")
        writeSeq(store, "CM_000002")
        writeSeq(store, "CM_000003")
        store.rebuildIndex()
        assertTrue(store.delete("CM_000002"))
        assertFalse(File(store.datasetDir, "CM_000002").exists())
        val rows = Csv.parse(File(store.datasetDir, DatasetIndexCsv.FILE_NAME).readText(StandardCharsets.UTF_8)).drop(1)
        assertEquals(listOf("CM_000001", "CM_000003"), rows.map { it[0] })
        assertFalse(store.delete("CM_000002"))
        assertFalse(store.delete("../CM_000001"))
        assertFalse(store.delete("CM_999999"))
        assertTrue(File(store.datasetDir, "CM_000001").isDirectory)
    }

    @Test
    fun singleExportZipPreservesDirectoryHierarchy() {
        val store = store()
        writeSeq(store, "CM_000001")
        File(File(store.datasetDir, "CM_000001"), "timestamps.csv").writeText(TimestampCsv.HEADER + "\n")
        store.rebuildIndex()
        val bytes = ByteArrayOutputStream().also { store.exportZip(listOf("CM_000001"), it) }.toByteArray()
        val entries = readZip(bytes)
        assertEquals(
            listOf("CM_000001/metadata.json", "CM_000001/timestamps.csv", "CM_000001/video.mp4"),
            entries.keys.toList(),
        )
        assertFalse(entries.containsKey(DatasetIndexCsv.FILE_NAME))
        assertTrue(String(entries["CM_000001/timestamps.csv"]!!, StandardCharsets.UTF_8).startsWith(TimestampCsv.HEADER))
        assertEquals(16, entries["CM_000001/video.mp4"]!!.size)
    }

    @Test
    fun batchExportZipAddsIndexAtRootAndSkipsInvalidIds() {
        val store = store()
        writeSeq(store, "CM_000001")
        writeSeq(store, "CM_000002")
        store.rebuildIndex()
        val bytes = ByteArrayOutputStream().also {
            store.exportZip(listOf("CM_000002", "CM_000001", "CM_000001", "../evil", "bad"), it)
        }.toByteArray()
        val entries = readZip(bytes)
        assertTrue(entries.containsKey("CM_000001/metadata.json"))
        assertTrue(entries.containsKey("CM_000002/metadata.json"))
        assertTrue(entries.containsKey(DatasetIndexCsv.FILE_NAME))
        assertTrue(entries.keys.none { it.contains("..") || it.startsWith("evil") })
        val index = String(entries[DatasetIndexCsv.FILE_NAME]!!, StandardCharsets.UTF_8)
        assertTrue(index.startsWith(DatasetIndexCsv.HEADER))
        assertEquals(3, Csv.parse(index).size)
        // Duplicate id appears once, not twice.
        assertEquals(1, entries.keys.count { it == "CM_000001/metadata.json" })
    }

    @Test
    fun exportZipToFileWritesArchiveAndOverwritesTarget() {
        val store = store()
        writeSeq(store, "CM_000001")
        val target = File(tmp.root, "export.zip")
        store.exportZipToFile(listOf("CM_000001"), target)
        assertTrue(target.isFile)
        assertTrue(target.length() > 0)
        val entries = readZip(target.readBytes())
        assertTrue(entries.containsKey("CM_000001/metadata.json"))
        store.exportZipToFile(listOf("CM_000001"), target)
        assertTrue(readZip(target.readBytes()).containsKey("CM_000001/video.mp4"))
        assertFalse(File(tmp.root, "export.zip.tmp").exists())
    }

    @Test
    fun recoveryCandidatesAreJournaledOrMetadataLessDirectories() {
        val store = store()
        writeSeq(store, "CM_000001") // healthy
        val journaled = writeSeq(store, "CM_000002", meta("CM_000002"))
        File(journaled, DatasetStore.JOURNAL_FILE).writeText("{}")
        val orphan = File(store.datasetDir, "CM_000003")
        orphan.mkdirs()
        File(orphan, "video.mp4.part").writeBytes(ByteArray(8))
        File(store.datasetDir, "CM_000004").mkdirs() // empty dir, no files
        val candidates = store.recoveryCandidates().map { it.name }
        assertEquals(listOf("CM_000002", "CM_000003"), candidates)
    }

    @Test
    fun findOnlyAcceptsExistingWellFormedSequenceIds() {
        val store = store()
        writeSeq(store, "CM_000001")
        assertNotNull(store.find("CM_000001"))
        assertNull(store.find("CM_000002"))
        assertNull(store.find("../CM_000001"))
        assertNull(store.find("CM_000001/../CM_000001"))
        assertNull(store.find(""))
    }

    @Test
    fun metadataJsonRoundTripsAllFieldsIncludingNulls() {
        val m = meta("CM_000005", category = "", scene = "", quality = "incomplete").copy(
            firmwareVersion = null,
            autoPlan = null,
            notes = listOf("note, with comma", "quote \" here"),
            dataQualityStatus = "incomplete",
            recordingIntegrity = "incomplete",
        )
        val text = JsonCodec.encode(m)
        assertTrue(text.contains("\"schema_version\": \"1.0\""))
        assertTrue(text.contains("\"initial_modality\": null"))
        assertTrue(text.contains("\"recording_integrity\": \"incomplete\""))
        val back = JsonCodec.decode<CaptureMetadata>(text)
        assertEquals(m, back)
    }

    private fun readZip(bytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var e = zip.nextEntry
            while (e != null) {
                out[e.name] = zip.readBytes()
                e = zip.nextEntry
            }
        }
        return out
    }
}
