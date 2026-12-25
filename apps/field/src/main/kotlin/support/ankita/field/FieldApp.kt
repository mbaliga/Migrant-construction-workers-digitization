package support.ankita.field

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bocw.shared.id.Uuid7
import support.ankita.api.http.ApiException
import support.ankita.api.http.OfflineException
import support.ankita.api.http.Session
import support.ankita.api.http.subjectOf
import support.ankita.api.model.Profile
import support.ankita.api.model.ShiftDto
import support.ankita.api.model.BundleSummary
import support.ankita.api.signing.ShiftEvent
import support.ankita.api.sync.LocalMirror
import support.ankita.api.sync.MirrorSnapshot
import support.ankita.api.sync.MirrorStore
import support.ankita.api.sync.OpQueue
import support.ankita.api.sync.OpenShift
import support.ankita.api.sync.OutItem
import support.ankita.api.sync.Outbox
import support.ankita.api.sync.PushOutcome
import support.ankita.api.sync.ShiftMemory
import support.ankita.api.sync.SyncRunner
import support.ankita.core.crash.CrashHandler
import support.ankita.core.net.CoreServices
import support.ankita.core.security.KeystoreSigner
import support.ankita.core.security.PromptText
import support.ankita.core.store.SecureFiles
import support.ankita.core.store.SecureOutboxStore
import support.ankita.core.store.SecureQueueStore
import support.ankita.core.sync.SyncAgent
import support.ankita.core.sync.SyncAgentProvider
import support.ankita.core.sync.SyncWorker
import java.lang.ref.WeakReference
import java.time.Instant

/** Who this phone belongs to after joining with an invite (T0). Not secret, but kept in the encrypted store. */
@Serializable
data class TechIdentity(val employeeCode: String, val deviceId: String, val techId: String, /** Where in the phone's key store their key is. */ val key: String = KEYS[0])

/** Two places for a device key: the next one is made while the one in use still works, and takes its place only when the sign-in has worked. */
private val KEYS = listOf("ankita.device.p256", "ankita.device.p256.next")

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
    private lateinit var signers: List<KeystoreSigner>

    /** The key of the tech this phone belongs to. */
    val signer: KeystoreSigner get() = (identity?.key ?: KEYS[0]).let { k -> signers.first { it.alias == k } }

    /** A new key next to the one in use, for a sign-in that may still fail. Never a key that somebody used before. The Boolean: it is in the phone's own security chip. */
    fun freshSigner(): Pair<KeystoreSigner, Boolean> {
        val used = identity?.key
        val fresh = signers.first { it.alias != used }
        fresh.delete()
        return fresh to fresh.ensureKey(this)
    }

    /** The sign-in with [fresh] worked: from now on this phone is [employeeCode]'s, and the key before is not needed. What it signed is signed already. */
    fun belongsTo(fresh: KeystoreSigner, employeeCode: String, deviceId: String, techId: String) {
        if (identity?.techId != techId) {      // the one before may not have signed out: nothing they looked at stays readable
            mirror.reset()
            core.etags.clear()
            lastProfile = null
            lastSyncAt = null
        }
        identity = TechIdentity(employeeCode, deviceId, techId, fresh.alias)
        signers.filter { it !== fresh }.forEach { it.delete() }
    }

    lateinit var mirror: LocalMirror
        private set
    lateinit var queue: OpQueue
        private set
    lateinit var outbox: Outbox
        private set

    private var currentActivity: WeakReference<FragmentActivity>? = null

    /** Admin view-as-tech state; observed by the UI (banner, read-only). */
    var emulation by mutableStateOf<Emulation?>(null)

    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)
        core = CoreServices(this, BuildConfig.API_BASE_URL, "ankita-field", BuildConfig.VERSION_NAME)
        signers = KEYS.map { alias ->
            KeystoreSigner(
                alias = alias,
                activity = { currentActivity?.get() },
                text = { PromptText(getString(support.ankita.core.R.string.core_biometric_title), getString(support.ankita.core.R.string.core_biometric_subtitle), getString(support.ankita.core.R.string.core_cancel)) },
            )
        }
        mirror = LocalMirror(SecureMirrorStore(core.files))
        val owner = { identity?.techId ?: "nobody" }
        queue = OpQueue(SecureQueueStore(core.files, owner), ::newId)
        outbox = Outbox(SecureOutboxStore(core.files, owner))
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

    /** The shift the server last knew this tech to be on, for when there is no signal. */
    private val shiftFile get() = "shift-${identity?.techId ?: "nobody"}.json"
    private var knownShift: OpenShift?
        get() = core.files.read(shiftFile)?.let { runCatching { json.decodeFromString(OpenShift.serializer(), it) }.getOrNull() }
        set(value) {
            if (value == null) core.files.delete(shiftFile) else core.files.write(shiftFile, json.encodeToString(OpenShift.serializer(), value))
        }

    /** The shift this tech is on, with the check-ins and check-outs that wait on this phone. */
    fun openShift(): OpenShift? = ShiftMemory.now(knownShift, outbox.waiting())

    /** Asks the server; without signal the phone's own memory stands. */
    suspend fun refreshShift(): ShiftDto? = core.api.currentShift().also { knownShift = ShiftMemory.of(it) }

    /** Everything on this phone that the server does not have yet and still wants. */
    fun unsent(): Int = outbox.waiting().size + queue.size()

    /** What the server said to forms sent in this run of the app, by the id of the form. */
    private val answers = java.util.concurrent.ConcurrentHashMap<String, BundleSummary>()
    fun answerTo(formId: String): BundleSummary? = answers[formId]

    /** Sends the signed check-ins and forms. One that the server refuses is set aside and does not stop the others. */
    suspend fun flushOutbox() = outbox.flush { item ->
        when (item.kind) {
            OutItem.CHECK_IN -> knownShift = ShiftMemory.of(core.api.shiftEventSigned(ShiftEvent.Kind.CHECK_IN, item.body).shift)
            OutItem.CHECK_OUT -> knownShift = ShiftMemory.of(core.api.shiftEventSigned(ShiftEvent.Kind.CHECK_OUT, item.body).shift)
            else -> answers[item.id] = core.api.createBundle(item.body).bundle
        }
    }

    /** One whole pass. The edits and the feed go on even when a check-in or a form is stuck, and the other way round. */
    suspend fun syncNow(): SyncRunner.Result {
        val stuck = runCatching { flushOutbox() }.exceptionOrNull()
        val refused = mutableListOf<PushOutcome.Rejected>()
        val r = SyncRunner(core.api, queue, mirror).runOnce { pushed -> refused += pushed.rejected; pushed.rejected.forEach(::noteRefusedEdit) }
        refused.filter { it.entity == "worker" }.map { it.entityId }.distinct().forEach { asOnServer(it) }
        stuck?.let { throw it }
        lastSyncAt = Instant.now().toString()
        return r
    }

    /** What was typed is not in the record: the phone shows the server's words again, or nothing when it has none for this tech. Without signal just now, the next sync brings them. */
    private suspend fun asOnServer(worker: String) {
        try {
            val now = core.api.worker(worker).value
            mirror.patchLocal("worker", worker, JsonObject(mapOf("trade" to JsonPrimitive(now.trade), "present_district" to JsonPrimitive(now.presentDistrict))))
        } catch (e: ApiException) {
            if (e.isNotFound) mirror.removeLocal("worker", worker) else mirror.fetchAgain()
        } catch (e: OfflineException) {
            mirror.fetchAgain()
        }
    }

    /** A correction the server does not take is not thrown away in silence: the tech sees whose it was and what they had changed. */
    private fun noteRefusedEdit(e: PushOutcome.Rejected) {
        val who = mirror.get(e.entity, e.entityId)?.str("full_name")
        val what = e.fields.joinToString(", ") { it.replace('_', ' ') }
        outbox.add(OutItem(e.opId, OutItem.EDIT, "", Instant.now().toString(), label = listOfNotNull(who, what).joinToString(": "), refused = e.code ?: "rejected"))
    }

    var lastSyncAt: String?
        get() = core.files.read("last-sync")
        set(value) {
            if (value == null) core.files.delete("last-sync") else core.files.write("last-sync", value)
        }

    fun newId(): String = synchronized(this) { Uuid7.generate() }

    /** Background pass for techs: signed check-ins and forms, then queued edits, then the region feed. */
    override fun syncAgent(): SyncAgent = object : SyncAgent {
        override suspend fun runOnce(): Boolean {
            if (!core.api.isSignedIn() || emulation != null) return true
            val session = core.tokens.current() ?: return true
            if (session.role != "field_tech") return true
            // between somebody else's sign-in and this phone becoming theirs: nothing of the one before goes out under the new name
            if (identity?.techId != subjectOf(session.accessToken)) return true
            syncNow()
            return true
        }
    }

    /**
     * Sign out: drop tokens, caches and the copy of the region. What was not sent stays on the phone, encrypted and under this tech's own name,
     * and goes out when they sign in again. The device key and identity stay unless [forgetDevice].
     */
    fun signOutLocal(forgetDevice: Boolean) {
        val keep = if (forgetDevice) null else identity
        val shift = shiftFile
        SyncWorker.cancelAll(this)
        emulation = null
        mirror.reset()
        core.wipeLocalData(keep = setOf(shift))
        if (forgetDevice) signers.forEach { it.delete() }
        identity = keep
    }
}
