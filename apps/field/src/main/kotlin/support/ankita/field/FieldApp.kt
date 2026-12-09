package support.ankita.field

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import support.ankita.api.http.ApiException
import support.ankita.api.http.OfflineException
import org.bocw.shared.id.Uuid7
import support.ankita.api.http.Session
import support.ankita.api.model.Profile
import support.ankita.api.signing.ShiftEvent
import support.ankita.api.sync.LocalMirror
import support.ankita.api.sync.MirrorSnapshot
import support.ankita.api.sync.MirrorStore
import support.ankita.api.sync.OpQueue
import support.ankita.api.sync.SyncRunner
import support.ankita.core.crash.CrashHandler
import support.ankita.core.net.CoreServices
import support.ankita.core.security.KeystoreSigner
import support.ankita.core.security.PromptText
import support.ankita.core.store.SecureFiles
import support.ankita.core.store.SecureQueueStore
import support.ankita.core.sync.SyncAgent
import support.ankita.core.sync.SyncAgentProvider
import support.ankita.core.sync.SyncWorker
import java.lang.ref.WeakReference
import java.time.Instant

/** Who this phone belongs to after joining with an invite (T0). Not secret, but kept in the encrypted store. */
@Serializable
data class TechIdentity(val employeeCode: String, val deviceId: String, val techId: String)

/** A signed check-in/out that could not be sent yet: re-sent byte for byte, so the server sees one event. */
/** A signed capture bundle made without signal (plan §3 T4–T9: capture fully offline); re-sent by the sync agent. */
@Serializable
data class PendingBundle(val id: String, val body: kotlinx.serialization.json.JsonObject, val createdAt: String)

@Serializable
data class PendingShiftEvent(val kind: String, val body: String, val createdAt: String)

/** View-as-tech session (A11): the admin's own session is kept in memory and restored at the end. */
data class Emulation(val sessionId: String, val techDisplay: String, val expiresAt: Instant, val adminSession: Session)

private val json = Json { ignoreUnknownKeys = true }

private class SecureMirrorStore(private val files: SecureFiles) : MirrorStore {
    override fun load(): MirrorSnapshot = files.read("mirror.json")?.let { runCatching { json.decodeFromString(MirrorSnapshot.serializer(), it) }.getOrNull() } ?: MirrorSnapshot()
    override fun save(snapshot: MirrorSnapshot) = files.write("mirror.json", json.encodeToString(MirrorSnapshot.serializer(), snapshot))
}

class FieldApp : Application(), SyncAgentProvider {
    lateinit var core: CoreServices
        private set
    lateinit var signer: KeystoreSigner
        private set
    lateinit var mirror: LocalMirror
        private set
    lateinit var queue: OpQueue
        private set

    private var currentActivity: WeakReference<FragmentActivity>? = null

    /** Admin view-as-tech state; observed by the UI (banner, read-only). */
    var emulation by mutableStateOf<Emulation?>(null)

    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)
        core = CoreServices(this, BuildConfig.API_BASE_URL, "ankita-field", BuildConfig.VERSION_NAME)
        signer = KeystoreSigner(
            alias = "ankita.device.p256",
            activity = { currentActivity?.get() },
            text = { PromptText(getString(support.ankita.core.R.string.core_biometric_title), getString(support.ankita.core.R.string.core_biometric_subtitle), getString(support.ankita.core.R.string.core_cancel)) },
        )
        mirror = LocalMirror(SecureMirrorStore(core.files))
        queue = OpQueue(SecureQueueStore(core.files), ::newId)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (activity is FragmentActivity) currentActivity = WeakReference(activity)
            }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        if (core.api.isSignedIn()) SyncWorker.schedule(this)
    }

    var identity: TechIdentity?
        get() = core.files.read("tech-identity.json")?.let { runCatching { json.decodeFromString(TechIdentity.serializer(), it) }.getOrNull() }
        set(value) {
            if (value == null) core.files.delete("tech-identity.json") else core.files.write("tech-identity.json", json.encodeToString(TechIdentity.serializer(), value))
        }

    /** Last profile, so a tech can open Today and Workers without signal. */
    var lastProfile: Profile?
        get() = core.files.read("profile.json")?.let { runCatching { json.decodeFromString(Profile.serializer(), it) }.getOrNull() }
        set(value) {
            if (value == null) core.files.delete("profile.json") else core.files.write("profile.json", json.encodeToString(Profile.serializer(), value))
        }

    var pendingShiftEvent: PendingShiftEvent?
        get() = core.files.read("pending-shift.json")?.let { runCatching { json.decodeFromString(PendingShiftEvent.serializer(), it) }.getOrNull() }
        set(value) {
            if (value == null) core.files.delete("pending-shift.json") else core.files.write("pending-shift.json", json.encodeToString(PendingShiftEvent.serializer(), value))
        }

    /** Signed bundles waiting for signal, oldest first (encrypted at rest like every SecureFiles entry). */
    var pendingBundles: List<PendingBundle>
        get() = core.files.read("pending-bundles.json")?.let { runCatching { json.decodeFromString(ListSerializer(PendingBundle.serializer()), it) }.getOrNull() } ?: emptyList()
        private set(value) {
            if (value.isEmpty()) core.files.delete("pending-bundles.json") else core.files.write("pending-bundles.json", json.encodeToString(ListSerializer(PendingBundle.serializer()), value))
        }

    /** Keeps a sealed bundle for later; the server is idempotent on the bundle id, so a re-send after a lost response is safe. */
    fun queueBundle(id: String, body: kotlinx.serialization.json.JsonObject) = synchronized(bundleLock) {
        pendingBundles = pendingBundles.filter { it.id != id } + PendingBundle(id, body, Instant.now().toString())
    }

    private val bundleLock = Any()

    /**
     * Sends stored bundles in order; stops at the first network failure. A bundle the server refuses for good (4xx other than auth and
     * rate limiting) is kept and skipped, so it is never silently lost. Returns how many are still pending.
     */
    suspend fun flushPendingBundles(): Int {
        for (b in pendingBundles) {
            try {
                core.api.createBundle(b.body)
                synchronized(bundleLock) { pendingBundles = pendingBundles.filter { it.id != b.id } }
            } catch (e: OfflineException) {
                break
            } catch (e: ApiException) {
                if (e.status == 401 || e.status == 429 || e.status >= 500) break
            }
        }
        return pendingBundles.size
    }

    var lastSyncAt: String?
        get() = core.files.read("last-sync")
        set(value) {
            if (value == null) core.files.delete("last-sync") else core.files.write("last-sync", value)
        }

    fun newId(): String = synchronized(this) { Uuid7.generate() }

    /** Sends a stored signed shift event; true when nothing is pending any more. */
    suspend fun flushPendingShiftEvent(): Boolean {
        val p = pendingShiftEvent ?: return true
        val kind = if (p.kind == "check_out") ShiftEvent.Kind.CHECK_OUT else ShiftEvent.Kind.CHECK_IN
        core.api.shiftEventSigned(kind, p.body)
        pendingShiftEvent = null
        return true
    }

    /** Background pass for techs: pending check-in/out, then push queued edits and pull the region feed. */
    override fun syncAgent(): SyncAgent = object : SyncAgent {
        override suspend fun runOnce(): Boolean {
            if (!core.api.isSignedIn() || emulation != null) return true
            if (core.tokens.current()?.role != "field_tech") return true
            flushPendingShiftEvent()
            flushPendingBundles()
            SyncRunner(core.api, queue, mirror).runOnce()
            lastSyncAt = Instant.now().toString()
            return true
        }
    }

    /** Sign out: drop tokens, caches, the mirror and queued edits. The device key and identity stay unless [forgetDevice]. */
    fun signOutLocal(forgetDevice: Boolean) {
        val keep = if (forgetDevice) null else identity
        SyncWorker.cancelAll(this)
        emulation = null
        mirror.reset()
        core.wipeLocalData()
        if (forgetDevice) signer.delete()
        identity = keep
    }
}
