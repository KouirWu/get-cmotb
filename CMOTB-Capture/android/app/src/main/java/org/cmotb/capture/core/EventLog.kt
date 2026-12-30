package org.cmotb.capture.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-memory application log (diagnostics page) plus fan-out for the per-sequence `capture.log`.
 *
 * Every message is redacted before it is stored. Listeners are invoked while holding the log lock
 * so that a line written to capture.log after [attach]'s snapshot is never lost or reordered.
 * Listeners must therefore be fast and must NOT call back into EventLog.
 */
class EventLog(private val clock: Clock, private val maxEntries: Int = 4000) {

    /**
     * Optional provider for secret literals (e.g. the current RTSP password) that must be scrubbed
     * from every log line as defense in depth. Set once by the application container.
     */
    @Volatile
    var secretsProvider: () -> Collection<String> = { emptyList() }

    data class Entry(
        val timeMs: Long,
        val level: String,
        val component: String,
        val message: String,
        val line: String,
    )

    private val lock = Any()
    private val buffer = ArrayDeque<Entry>()
    private val listeners = CopyOnWriteArrayList<(Entry) -> Unit>()
    private val _recent = MutableStateFlow<List<Entry>>(emptyList())
    val recent: StateFlow<List<Entry>> = _recent

    fun log(level: String, component: String, message: String) {
        val now = clock.wallTimeMs()
        val secrets = runCatching { secretsProvider() }.getOrDefault(emptyList())
        val clean = Redactor.redact(message.replace('\n', ' ').replace('\r', ' '), secrets)
        val entry = Entry(
            timeMs = now,
            level = level,
            component = component,
            message = clean,
            line = "${IsoTime.utc(now)} ${level.padEnd(5)} ${component.padEnd(12)} $clean",
        )
        synchronized(lock) {
            buffer.addLast(entry)
            while (buffer.size > maxEntries) buffer.removeFirst()
            _recent.value = buffer.toList().takeLast(180)
            for (listener in listeners) {
                runCatching { listener(entry) }
            }
        }
    }

    fun debug(component: String, message: String) = log("DEBUG", component, message)
    fun info(component: String, message: String) = log("INFO", component, message)
    fun warn(component: String, message: String) = log("WARN", component, message)
    fun error(component: String, message: String) = log("ERROR", component, message)

    /**
     * Atomically gets the current snapshot and subscribes to future entries.
     * [snapshotSink] is invoked while the log lock is held (before any listener call), so
     * writing the snapshot first preserves order.
     */
    fun attach(snapshotSink: (List<Entry>) -> Unit, listener: (Entry) -> Unit) {
        synchronized(lock) {
            snapshotSink(buffer.toList())
            listeners.add(listener)
        }
    }

    fun detach(listener: (Entry) -> Unit) {
        synchronized(lock) { listeners.remove(listener) }
    }

    fun snapshot(): List<Entry> = synchronized(lock) { buffer.toList() }
}
