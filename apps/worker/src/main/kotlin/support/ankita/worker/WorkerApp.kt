package support.ankita.worker

import android.app.Application
import support.ankita.core.crash.CrashHandler
import support.ankita.core.net.CoreServices
import support.ankita.core.speech.ClipPlayer
import support.ankita.core.speech.Listener
import support.ankita.core.speech.Speaker
import support.ankita.core.sync.SyncAgent
import support.ankita.core.sync.SyncAgentProvider
import support.ankita.core.sync.SyncWorker

class WorkerApp : Application(), SyncAgentProvider {
    lateinit var core: CoreServices
        private set

    val speaker: Speaker by lazy { Speaker(this) }
    val clips: ClipPlayer by lazy { ClipPlayer() }
    val listener: Listener by lazy { Listener(this) }

    /** The signed-in worker's id (JWT subject), kept in the encrypted store. */
    var workerId: String?
        get() = core.files.read(WORKER_ID_FILE)
        set(value) {
            if (value == null) core.files.delete(WORKER_ID_FILE) else core.files.write(WORKER_ID_FILE, value)
        }

    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)
        core = CoreServices(this, BuildConfig.API_BASE_URL, "ankita-worker", BuildConfig.VERSION_NAME)
        if (core.api.isSignedIn()) SyncWorker.schedule(this)
    }

    /** Background pass: refresh the home-screen cache so the app opens with today's chips even without signal. */
    override fun syncAgent(): SyncAgent = object : SyncAgent {
        override suspend fun runOnce(): Boolean {
            if (!core.api.isSignedIn()) return true
            core.api.mySchemes()
            return true
        }
    }

    fun signOutLocal() {
        SyncWorker.cancelAll(this)
        core.wipeLocalData()
    }

    companion object {
        private const val WORKER_ID_FILE = "worker-id"
    }
}
