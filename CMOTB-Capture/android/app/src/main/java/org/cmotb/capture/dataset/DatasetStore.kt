package org.cmotb.capture.dataset

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object DatasetPaths {
    const val SEQUENCE_PREFIX = "CM_"
    const val SEQUENCE_ID_PATTERN = "^CM_[0-9]{6}$"

    fun sequenceId(number: Int): String = String.format(Locale.US, "CM_%06d", number)

    fun parseSequenceNumber(sequenceId: String): Int? =
        if (Regex(SEQUENCE_ID_PATTERN).matches(sequenceId)) sequenceId.removePrefix("CM_").toIntOrNull() else null

    fun sequenceIdFromDirName(name: String): Int? = parseSequenceNumber(name)

    /** Resolves `name` strictly below [base]; returns null for traversal attempts or separators. */
    fun safeChild(base: File, name: String): File? {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name == "." || name == "..") return null
        val baseCanonical = try {
            base.canonicalFile
        } catch (_: Exception) {
            base.absoluteFile
        }
        val child = File(base, name)
        val childCanonical = try {
            child.canonicalFile
        } catch (_: Exception) {
            return null
        }
        return if (childCanonical.parentFile == baseCanonical) childCanonical else null
    }
}

data class SequenceSummary(
    val dir: File,
    val sequenceId: String,
    val metadata: CaptureMetadata?,
    val videoFile: File?,
    val hasJournal: Boolean,
    val totalBytes: Long,
) {
    val hasVideo: Boolean get() = videoFile != null && videoFile.isFile && videoFile.length() > 0
}

/**
 * File-system level dataset operations (pure JVM, testable). All writes are atomic
 * (temp file + rename) so a crash never leaves a half-written metadata/index file.
 */
class DatasetStore(val datasetDir: File) {
    private val lock = Any()

    fun sequenceDirs(): List<File> {
        val dirs = datasetDir.listFiles { f -> f.isDirectory && DatasetPaths.parseSequenceNumber(f.name) != null } ?: emptyArray()
        return dirs.sortedBy { it.name }
    }

    fun find(sequenceId: String): File? {
        if (DatasetPaths.parseSequenceNumber(sequenceId) == null) return null
        val dir = DatasetPaths.safeChild(datasetDir, sequenceId) ?: return null
        return if (dir.isDirectory) dir else null
    }

    /** Next sequence id: max(existing directory numbers, persisted high-water mark) + 1. Never reuses a directory. */
    fun nextSequenceId(highWaterMark: Int = 0): String {
        val existing = sequenceDirs().mapNotNull { DatasetPaths.parseSequenceNumber(it.name) }.maxOrNull() ?: 0
        return DatasetPaths.sequenceId(maxOf(existing, highWaterMark, 0) + 1)
    }

    fun readMetadata(dir: File): CaptureMetadata? {
        val file = File(dir, METADATA_FILE)
        if (!file.isFile) return null
        return try {
            JsonCodec.json.decodeFromString(CaptureMetadata.serializer(), file.readText(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    fun readJournal(dir: File): RecordingJournal? {
        val file = File(dir, JOURNAL_FILE)
        if (!file.isFile) return null
        return try {
            JsonCodec.json.decodeFromString(RecordingJournal.serializer(), file.readText(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    fun scan(): List<SequenceSummary> {
        return sequenceDirs().map { dir ->
            val video = File(dir, VIDEO_FILE).takeIf { it.isFile && it.length() > 0 }
            val totalBytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            SequenceSummary(
                dir = dir,
                sequenceId = dir.name,
                metadata = readMetadata(dir),
                videoFile = video,
                hasJournal = File(dir, JOURNAL_FILE).isFile,
                totalBytes = totalBytes,
            )
        }
    }

    /** Rebuilds dataset_index.csv from metadata.json files (sorted by sequence_id). */
    fun rebuildIndex(): List<DatasetIndexRow> {
        synchronized(lock) {
            val rows = sequenceDirs().mapNotNull { dir -> readMetadata(dir)?.let { DatasetIndexRow.fromMetadata(it) } }
            writeAtomic(File(datasetDir, DatasetIndexCsv.FILE_NAME), DatasetIndexCsv.render(rows))
            return rows
        }
    }

    /**
     * Applies operator edits to target_category / scene_type and rebuilds the index.
     * Both values are schema strings: an empty edit is stored as "" (never null).
     */
    fun updateAnnotation(sequenceId: String, targetCategory: String, sceneType: String): CaptureMetadata? {
        synchronized(lock) {
            val dir = find(sequenceId) ?: return null
            val current = readMetadata(dir) ?: return null
            val updated = current.copy(targetCategory = targetCategory.trim(), sceneType = sceneType.trim())
            writeAtomic(File(dir, METADATA_FILE), JsonCodec.encode(updated))
            rebuildIndex()
            return updated
        }
    }

    fun delete(sequenceId: String): Boolean {
        synchronized(lock) {
            val dir = find(sequenceId) ?: return false
            val parentCanonical = datasetDir.canonicalFile
            if (dir.canonicalFile.parentFile != parentCanonical) return false
            val ok = dir.deleteRecursively()
            rebuildIndex()
            return ok
        }
    }

    /**
     * Exports the selected sequence directories as a zip stream, preserving directory layout
     * (`CM_000001/...`). For a batch export dataset_index.csv is added at the archive root.
     */
    fun exportZip(sequenceIds: List<String>, out: OutputStream) {
        synchronized(lock) {
            ZipOutputStream(out).use { zip ->
                val ids = sequenceIds.distinct().filter { DatasetPaths.parseSequenceNumber(it) != null }
                for (id in ids) {
                    val dir = find(id) ?: continue
                    dir.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(dir).invariantSeparatorsPath }.forEach { f ->
                        val rel = f.relativeTo(dir).invariantSeparatorsPath
                        zip.putNextEntry(ZipEntry("$id/$rel"))
                        f.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                if (ids.size > 1) {
                    val index = File(datasetDir, DatasetIndexCsv.FILE_NAME)
                    if (index.isFile) {
                        zip.putNextEntry(ZipEntry(DatasetIndexCsv.FILE_NAME))
                        index.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
        }
    }

    fun exportZipToFile(sequenceIds: List<String>, target: File) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { exportZip(sequenceIds, it) }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw java.io.IOException("无法写入导出文件: ${target.absolutePath}")
            }
        }
    }

    /** Directories left by an interrupted recording (journal still present) or missing metadata. */
    fun recoveryCandidates(): List<File> = sequenceDirs().filter { dir ->
        File(dir, JOURNAL_FILE).isFile || (!File(dir, METADATA_FILE).isFile && (File(dir, VIDEO_FILE).isFile || dir.listFiles()?.isNotEmpty() == true))
    }

    companion object {
        const val METADATA_FILE = "metadata.json"
        const val QUALITY_FILE = "quality_report.json"
        const val SWITCH_FILE = "switch_events.json"
        const val TIMESTAMPS_FILE = "timestamps.csv"
        const val LOG_FILE = "capture.log"
        const val VIDEO_FILE = "video.mp4"
        const val VIDEO_PART_FILE = "video.mp4.part"
        const val JOURNAL_FILE = "recording.work.json"
        const val INDEX_FILE = DatasetIndexCsv.FILE_NAME

        fun writeAtomic(target: File, text: String) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(text, StandardCharsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    throw java.io.IOException("无法原子写入 ${target.absolutePath}")
                }
            }
        }
    }
}
