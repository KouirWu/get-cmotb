package org.cmotb.capture

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.cmotb.capture.camera.CameraController
import org.cmotb.capture.camera.UnavailableModalityController
import org.cmotb.capture.connection.EthernetMonitor
import org.cmotb.capture.core.AndroidClock
import org.cmotb.capture.core.Clock
import org.cmotb.capture.core.EventLog
import org.cmotb.capture.dataset.DatasetStore
import org.cmotb.capture.dataset.SequenceCounter
import org.cmotb.capture.recording.RecoveryManager
import org.cmotb.capture.settings.KeystorePasswordStore
import org.cmotb.capture.settings.SettingsRepository
import org.cmotb.capture.streaming.CaptureEngine
import org.cmotb.capture.streaming.PreviewDecoder
import java.io.File

/**
 * Application-wide singletons. One capture engine per process; the UI only observes its state.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val clock: Clock = AndroidClock
    val log = EventLog(clock)

    /** App-specific external storage; no legacy storage permission is required. */
    val datasetDir: File = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "CMOTB-Capture/dataset")
    val store = DatasetStore(datasetDir)
    val sequenceCounter = SequenceCounter(appContext, store)

    private val passwordStore = KeystorePasswordStore(appContext) { message -> log.warn("settings", message) }
    val settingsRepo = SettingsRepository(appContext, passwordStore) { message -> log.warn("settings", message) }

    init {
        log.secretsProvider = {
            val password = settingsRepo.state.value.password
            if (password.isNotEmpty()) listOf(password) else emptyList()
        }
    }

    val ethernet = EthernetMonitor(appContext, log)
    val controller: CameraController = UnavailableModalityController()
    val previewDecoder = PreviewDecoder(log)

    /** Engine ticker/collectors run on the main thread; blocking RTSP work runs on its own IO scope. */
    val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val engine = CaptureEngine(
        scope = engineScope,
        clock = clock,
        log = log,
        settingsRepo = settingsRepo,
        ethernet = ethernet,
        store = store,
        sequenceCounter = sequenceCounter,
        controller = controller,
        previewDecoder = previewDecoder,
    )

    @Volatile
    var recoveryMessages: List<String> = emptyList()
        private set

    fun start() {
        settingsRepo.load()
        ethernet.start()
        previewDecoder.start()
        engine.refreshSequenceHint()
        appScope.launch {
            try {
                recoveryMessages = RecoveryManager(store, clock, log).run().messages
                engine.refreshSequenceHint()
            } catch (t: Throwable) {
                log.error("recovery", "startup recovery failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    fun stop() {
        runCatching { previewDecoder.release() }
        runCatching { ethernet.stop() }
    }
}

class CmotbApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.start()
    }

    override fun onTerminate() {
        super.onTerminate()
        container.stop()
    }
}

/** Convenience accessor for activities/services. */
val Context.appContainer: AppContainer
    get() = (applicationContext as CmotbApp).container
