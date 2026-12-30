package org.cmotb.capture.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * RateWindow is shared between the RTSP reader thread (`onAccessUnit`) and the engine ticker /
 * UI thread (`fps`, `kbps`, `sampleCount`, `clear`). A MuMu smoke run crashed with
 * `ConcurrentModificationException` in `RateWindow.kbps` before every access was put under one
 * lock; these tests pin the window arithmetic and the thread-safety contract.
 */
class RateWindowTest {

    @Test
    fun emptyWindowReportsZeroRateAndBitrate() {
        val w = RateWindow(2000L)
        assertEquals(0.0, w.fps(10_000L), 0.0)
        assertEquals(0.0, w.kbps(10_000L), 0.0)
        assertEquals(0, w.sampleCount(10_000L))
    }

    @Test
    fun samplesInsideTheWindowAreCountedForFpsAndBitrate() {
        val w = RateWindow(2000L)
        w.onAccessUnit(1000L, 1000)
        w.onAccessUnit(1500L, 3000)
        // 2 samples in a 2000 ms window -> 2 * 1000 / 2000 = 1.0 fps.
        assertEquals(1.0, w.fps(2500L), 1e-9)
        // (1000 + 3000) bytes * 8 bits / 2000 ms == 16 kbit/s.
        assertEquals(16.0, w.kbps(2500L), 1e-9)
        assertEquals(2, w.sampleCount(2500L))
    }

    @Test
    fun samplesOlderThanTheWindowArePrunedOnRead() {
        val w = RateWindow(2000L)
        w.onAccessUnit(0L, 500)
        w.onAccessUnit(1000L, 500)
        // At now = 2600: cutoff = 600, so the sample at t=0 is outside the window.
        assertEquals(1, w.sampleCount(2600L))
        assertEquals(0.5, w.fps(2600L), 1e-9)
        // 500 bytes * 8 / 2000 ms = 2 kbit/s.
        assertEquals(2.0, w.kbps(2600L), 1e-9)
    }

    @Test
    fun sampleExactlyOnTheWindowBoundaryIsKept() {
        val w = RateWindow(1000L)
        w.onAccessUnit(100L, 250)
        // cutoff = 1100 - 1000 = 100; "< cutoff" is removed, equality is kept.
        assertEquals(1, w.sampleCount(1100L))
        assertEquals(0, w.sampleCount(1101L))
    }

    @Test
    fun arrivalAlsoPrunesOldSamplesSoMemoryStaysBounded() {
        val w = RateWindow(1000L)
        var t = 0L
        repeat(10_000) {
            w.onAccessUnit(t, 10)
            t += 10
        }
        // Only the last 1001 ms worth of arrivals may remain.
        assertTrue("unexpectedly many samples: " + w.sampleCount(t), w.sampleCount(t) <= 101)
        assertTrue(w.sampleCount(t) >= 99)
    }

    @Test
    fun clearDropsEverything() {
        val w = RateWindow(2000L)
        w.onAccessUnit(10L, 100)
        w.onAccessUnit(20L, 100)
        assertEquals(2, w.sampleCount(30L))
        w.clear()
        assertEquals(0, w.sampleCount(30L))
        assertEquals(0.0, w.kbps(30L), 0.0)
    }

    @Test
    fun largeByteSizesDoNotOverflowTheBitrateSum() {
        val w = RateWindow(1000L)
        w.onAccessUnit(500L, 1_000_000)
        w.onAccessUnit(600L, 1_000_000)
        // 2,000,000 bytes * 8 / 1000 ms = 16,000 kbit/s (computed in Long).
        assertEquals(16_000.0, w.kbps(700L), 1e-9)
    }

    @Test
    fun multipleSamplesAtSameInstantAllCount() {
        val w = RateWindow(1000L)
        w.onAccessUnit(100L, 10)
        w.onAccessUnit(100L, 10)
        w.onAccessUnit(100L, 10)
        assertEquals(3, w.sampleCount(100L))
        assertEquals(3.0, w.fps(100L), 1e-9)
    }

    /**
     * Regression test for the on-device crash: one thread appends access units (and arrival-time
     * eviction trips the deque), while other threads compute fps/kbps/sampleCount and call clear.
     * Before RateWindow was synchronized this reliably produced ConcurrentModificationException
     * from `samples.sumOf { ... }` in kbps; now it must complete without any exception.
     */
    @Test
    fun concurrentProducersReadersAndClearNeverThrow() {
        val w = RateWindow(2000L)
        val error = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(1)
        val producersDone = CountDownLatch(3)
        val stop = AtomicBoolean(false)

        val producers = (0 until 3).map { p ->
            Thread({
                start.await()
                try {
                    var t = 0L
                    for (i in 0 until 25_000) {
                        // Advancing timestamps keep the window sliding (constant eviction) and
                        // the byte sizes vary so kbps has real work to do.
                        w.onAccessUnit(t, 200 + (i % 11) * 50)
                        t += 4
                        if (i % 7 == 0) Thread.yield()
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    producersDone.countDown()
                }
                if (p == 2) stop.set(true)
            }, "rate-window-producer-$p")
        }

        val readers = (0 until 3).map {
            Thread({
                start.await()
                try {
                    while (!stop.get()) {
                        val now = System.nanoTime() / 1_000_000
                        val fps = w.fps(now)
                        val kbps = w.kbps(now)
                        val count = w.sampleCount(now)
                        assertTrue("negative fps: $fps", fps >= 0.0)
                        assertTrue("negative kbps: $kbps", kbps >= 0.0)
                        assertTrue("negative count: $count", count >= 0)
                        if (count == 0) w.clear()
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                }
            }, "rate-window-reader-$it")
        }

        (producers + readers).forEach { it.start() }
        start.countDown()
        assertTrue("producers timed out", producersDone.await(30, TimeUnit.SECONDS))
        readers.forEach { it.join(30_000) }
        producers.forEach { it.join(5_000) }
        assertNull("concurrent RateWindow access threw: ${error.get()}", error.get())

        // After the storm the window must still be internally consistent: driving it with a
        // single timestamp yields the same answer from fps/kbps/sampleCount.
        w.clear()
        w.onAccessUnit(1000L, 100)
        w.onAccessUnit(1500L, 300)
        assertEquals(2, w.sampleCount(1600L))
        assertEquals(1.0, w.fps(1600L), 1e-9)
        assertEquals(1.6, w.kbps(1600L), 1e-9)
    }

    /** A single reader hammering kbps while a single producer appends: the exact crash shape. */
    @Test
    fun readerLoopDuringContinuousArrivalDoesNotThrow() {
        val w = RateWindow(500L)
        val error = AtomicReference<Throwable?>(null)
        val done = AtomicBoolean(false)
        val producer = Thread({
            try {
                var t = 0L
                repeat(20_000) {
                    w.onAccessUnit(t, 1_000 + it)
                    t += 1
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                done.set(true)
            }
        }, "rate-window-fast-producer")

        producer.start()
        try {
            var reads = 0L
            var now = 0L
            while (!done.get()) {
                now += 1
                w.kbps(now)
                w.fps(now)
                reads++
            }
            assertTrue("reader never ran", reads > 0)
        } catch (t: Throwable) {
            error.compareAndSet(null, t)
        } finally {
            producer.join(20_000)
        }
        assertNull("concurrent RateWindow access threw: ${error.get()}", error.get())
    }
}
