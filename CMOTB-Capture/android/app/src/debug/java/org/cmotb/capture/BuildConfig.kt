package org.cmotb.capture

/**
 * Debug build constants (hand-written per build type; see app/build.gradle.kts).
 *
 * ALLOW_TEST_TRANSPORT is TRUE only in debug: it can enable the explicit "TEST ONLY: use current
 * network when no Ethernet" joint-debug switch (default OFF). Release is compiled with FALSE, so
 * production RTSP can only bind to a TRANSPORT_ETHERNET Network.
 */
object BuildConfig {
    const val APPLICATION_ID: String = "org.cmotb.capture"
    const val VERSION_NAME: String = "0.1.0"
    const val VERSION_CODE: Int = 1
    const val DEBUG: Boolean = true
    const val BUILD_TYPE: String = "debug"
    const val ALLOW_TEST_TRANSPORT: Boolean = true
}
