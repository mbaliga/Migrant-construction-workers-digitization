package support.ankita.api.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import support.ankita.api.http.ApiException
import support.ankita.api.http.OfflineException
import support.ankita.api.http.SessionExpiredException
import support.ankita.api.model.ShiftDto

/**
 * Something signed on this phone that the server has to get: a check-in or check-out, or a filled-in form. [body] is sent byte for byte, so the
 * server knows a repeat. [refused]: the server's code when it will never take it; it is kept and shown, and holds up nothing else.
 */
@Serializable
data class OutItem(
    val id: String,
    val kind: String,
    val body: String,
    val createdAt: String,
    /** The site of a check-in, so that the check-out without signal knows it. */
    val siteId: String? = null,
    /** For the list on the screen: the worker's name on a form, what was changed for a correction. */
    val label: String? = null,
    val refused: String? = null,
) {
    val isShift: Boolean get() = kind == CHECK_IN || kind == CHECK_OUT

    companion object {
        const val CHECK_IN = "check_in"
        const val CHECK_OUT = "check_out"
        const val FORM = "form"

        /** A correction the server refused: nothing to send again, but the tech has to know. */
        const val EDIT = "edit"
    }
}

interface OutboxStore {
    fun load(): List<OutItem>
    fun save(items: List<OutItem>)
}

class InMemoryOutboxStore : OutboxStore {
    private var items: List<OutItem> = emptyList()
    override fun load() = items
    override fun save(items: List<OutItem>) { this.items = items }
}

/**
 * Signed things waiting for the server, oldest first (pure logic). Rules:
 *  - one refused item never stops the others: it is marked and set aside, and the rest goes on;
 *  - check-ins and check-outs keep their order: when one could not be sent yet, the later ones wait too;
 *  - no signal or an ended session stops the pass, and everything stays;
 *  - nothing leaves the list without the server's yes, or the tech taking it off.
 */
class Outbox(private val store: OutboxStore) {
    private val lock = Any()
    private val sending = Mutex()

    fun all(): List<OutItem> = synchronized(lock) { store.load() }
    fun waiting(): List<OutItem> = all().filter { it.refused == null }
    fun refused(): List<OutItem> = all().filter { it.refused != null }
    fun find(id: String): OutItem? = all().firstOrNull { it.id == id }

    fun add(item: OutItem) = synchronized(lock) { store.save(store.load().filter { it.id != item.id } + item) }
    fun remove(id: String) = synchronized(lock) { store.save(store.load().filter { it.id != id }) }
    private fun refuse(id: String, code: String) = synchronized(lock) { store.save(store.load().map { if (it.id == id) it.copy(refused = code) else it }) }

    /** Sends what waits. [send] returns when the server has it. Throws only when nothing can be sent now: [OfflineException] or [SessionExpiredException]. */
    suspend fun flush(send: suspend (OutItem) -> Unit) = sending.withLock {
        var shiftsHeld = false
        for (item in waiting()) {
            if (item.isShift && shiftsHeld) continue
            try {
                send(item)
                remove(item.id)
            } catch (e: OfflineException) {
                throw e
            } catch (e: SessionExpiredException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (forGood(e.status)) refuse(item.id, e.code ?: "http_${e.status}") else if (item.isShift) shiftsHeld = true
            } catch (e: Exception) {
                if (item.isShift) shiftsHeld = true
            }
        }
    }

    companion object {
        /** The same request will get the same answer: a client error that is neither about the session nor about waiting. */
        fun forGood(status: Int): Boolean = status in 400..499 && status != 401 && status != 408 && status != 425 && status != 429
    }
}

/** The shift a tech is on, as far as this phone knows. */
@Serializable
data class OpenShift(val since: String, val siteId: String? = null)

object ShiftMemory {
    /** What the server says, for the next time there is no signal. */
    fun of(shift: ShiftDto?): OpenShift? = shift?.takeIf { it.checkOutAt == null }?.let { OpenShift(it.checkInAt, it.siteId) }

    /** The last answer of the server, plus the check-ins and check-outs that it has not got yet. */
    fun now(known: OpenShift?, waiting: List<OutItem>): OpenShift? = waiting.filter { it.isShift && it.refused == null }.fold(known) { open, item ->
        if (item.kind == OutItem.CHECK_IN) open ?: OpenShift(item.createdAt, item.siteId) else null
    }
}
