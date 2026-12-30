package org.cmotb.capture.dataset

import android.content.Context

/**
 * Monotonic sequence-number allocator. Sequence ids are never reused: the highest allocated number
 * is persisted in app-private prefs, and [DatasetStore.nextSequenceId] also considers existing
 * directories. Call [allocateNext] exactly once when a recording session directory is created.
 */
class SequenceCounter(context: Context, private val store: DatasetStore) {
    private val prefs = context.applicationContext.getSharedPreferences("cmotb_sequence", Context.MODE_PRIVATE)

    @Synchronized
    fun peekNext(): String = store.nextSequenceId(prefs.getInt(KEY_HIGH_WATER, 0))

    @Synchronized
    fun allocateNext(): String {
        val id = peekNext()
        val n = DatasetPaths.parseSequenceNumber(id) ?: 0
        val high = maxOf(prefs.getInt(KEY_HIGH_WATER, 0), n)
        prefs.edit().putInt(KEY_HIGH_WATER, high).apply()
        return id
    }

    companion object {
        private const val KEY_HIGH_WATER = "high_water"
    }
}
