package org.cmotb.capture

/**
 * Release build constants (hand-written per build type; see app/build.gradle.kts).
 * ALLOW_TEST_TRANSPORT is FALSE: the non-Ethernet fallback transport cannot be enabled in release.
 */
object BuildConfig {
    const val APPLICATION_ID: String = "org.cmotb.capture"
    const val VERSION_NAME: String = "0.1.0"
    const val VERSION_CODE: Int = 1
    const val DEBUG: Boolean = false
    const val BUILD_TYPE: String = "release"
    const val ALLOW_TEST_TRANSPORT: Boolean = false
}
