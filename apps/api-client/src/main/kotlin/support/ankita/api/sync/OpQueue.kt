package support.ankita.api.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import support.ankita.api.model.PushOperation
import support.ankita.api.model.PushResult

/** One offline edit waiting for `POST /v1/sync/push`. [opId] is a UUIDv7 and is never reused for different content. */
@Serializable
data class QueuedOp(
    val opId: String,
    val entity: String,
    val entityId: String,
    val baseVersion: Int,
    val patch: JsonObject,
    val createdAtMs: Long,
    val attempts: Int = 0,
    val notBeforeMs: Long = 0,
) {
    fun toWire() = PushOperation(opId, entity, entityId, baseVersion, patch)
}

/** Where the queue lives between app runs (an encrypted file on the phone, memory in tests). */
interface QueueStore {
    fun load(): List<QueuedOp>
    fun save(ops: List<QueuedOp>)
}

class InMemoryQueueStore : QueueStore {
    private var ops: List<QueuedOp> = emptyList()
    override fun load() = ops
    override fun save(ops: List<QueuedOp>) { this.ops = ops }
}

/** What happened to each op of a push, for the UI ("saved", "office will review", "could not save"). */
data class PushOutcome(
    val applied: List<Applied> = emptyList(),
    val conflicts: List<Conflict> = emptyList(),
    val rejected: List<Rejected> = emptyList(),
    val stillQueued: Int = 0,
) {
    data class Applied(val entity: String, val entityId: String, val newVersion: Int?)
    data class Conflict(val entity: String, val entityId: String, val conflictId: String?)
    data class Rejected(val entity: String, val entityId: String, val code: String?, val opId: String, val fields: Set<String>)
}

/**
 * The offline op queue (pure logic, docs/sync.md). Rules:
 * - ops are pushed in creation order, at most one op per entity per batch, so a later edit is sent only after the
 *   earlier one's result is known;
 * - a not-yet-sent op for the same entity is merged into (later keys win) instead of queuing a second op; an op that was
 *   already attempted is never changed, because the server may have stored it under its op_id;
 * - `applied`: the op leaves the queue and later ops on that entity are rebased onto the new version (they were made
 *   on top of it locally);
 * - `duplicate`: the server saw this op_id before; handled as its `original_status`;
 * - `conflict` / `rejected`: the op leaves the queue and is reported; server state wins until an admin resolves it;
 * - transport failure: every op of the batch stays, with exponential backoff (30 s doubling, max 30 min).
 */
class OpQueue(
    private val store: QueueStore,
    private val newOpId: () -> String,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    fun pending(): List<QueuedOp> = synchronized(lock) { store.load() }

    fun size(): Int = pending().size

    fun enqueue(entity: String, entityId: String, baseVersion: Int, patch: JsonObject): QueuedOp = synchronized(lock) {
        require(entity in ENTITIES) { "entity must be one of $ENTITIES" }
        require(patch.isNotEmpty()) { "empty patch" }
        val ops = store.load().toMutableList()
        val idx = ops.indexOfLast { it.entity == entity && it.entityId == entityId }
        if (idx >= 0 && ops[idx].attempts == 0) {
            val merged = ops[idx].copy(patch = JsonObject(ops[idx].patch + patch))
            ops[idx] = merged
            store.save(ops)
            return merged
        }
        val base = if (idx >= 0) ops[idx].baseVersion else baseVersion
        val op = QueuedOp(newOpId(), entity, entityId, base, patch, nowMs())
        ops += op
        store.save(ops)
        op
    }

    /** Next ops to push now: creation order, one per entity, not in backoff, at most [max] (server limit 200). */
    fun nextBatch(max: Int = MAX_BATCH): List<QueuedOp> = synchronized(lock) {
        val now = nowMs()
        val seen = HashSet<String>()
        val out = ArrayList<QueuedOp>()
        for (op in store.load()) {
            val key = op.entity + "/" + op.entityId
            if (!seen.add(key)) continue
            if (op.notBeforeMs > now) continue
            out += op
            if (out.size == max.coerceAtMost(MAX_BATCH)) break
        }
        out
    }

    fun onPushed(batch: List<QueuedOp>, results: List<PushResult>): PushOutcome = synchronized(lock) {
        val byId = results.filter { it.opId != null }.associateBy { it.opId!! }
        val ops = store.load().toMutableList()
        val applied = ArrayList<PushOutcome.Applied>()
        val conflicts = ArrayList<PushOutcome.Conflict>()
        val rejected = ArrayList<PushOutcome.Rejected>()
        for (op in batch) {
            val r = byId[op.opId]
            val i = ops.indexOfFirst { it.opId == op.opId }
            if (i < 0) continue
            if (r == null) {
                ops[i] = backoff(ops[i])
                continue
            }
            val status = if (r.status == "duplicate") r.originalStatus ?: "applied" else r.status
            when (status) {
                "applied" -> {
                    ops.removeAt(i)
                    val nv = r.newVersion
                    if (nv != null) {
                        for (j in ops.indices) {
                            val o = ops[j]
                            if (o.entity == op.entity && o.entityId == op.entityId && o.baseVersion == op.baseVersion) {
                                ops[j] = o.copy(baseVersion = nv)
                            }
                        }
                    }
                    applied += PushOutcome.Applied(op.entity, op.entityId, nv)
                }
                "conflict" -> {
                    ops.removeAt(i)
                    conflicts += PushOutcome.Conflict(op.entity, op.entityId, r.conflictId)
                }
                "rejected" -> {
                    ops.removeAt(i)
                    rejected += PushOutcome.Rejected(op.entity, op.entityId, r.code, op.opId, op.patch.keys)
                }
                else -> ops[i] = backoff(ops[i])
            }
        }
        store.save(ops)
        PushOutcome(applied, conflicts, rejected, ops.size)
    }

    /** The push call itself failed (offline, 5xx): keep everything, back off. */
    fun onTransportFailure(batch: List<QueuedOp>) = synchronized(lock) {
        val ids = batch.map { it.opId }.toSet()
        store.save(store.load().map { if (it.opId in ids) backoff(it) else it })
    }

    private fun backoff(op: QueuedOp): QueuedOp {
        val attempts = op.attempts + 1
        val delay = (BASE_BACKOFF_MS shl (attempts - 1).coerceAtMost(6)).coerceAtMost(MAX_BACKOFF_MS)
        return op.copy(attempts = attempts, notBeforeMs = nowMs() + delay)
    }

    companion object {
        const val MAX_BATCH = 200
        const val BASE_BACKOFF_MS = 30_000L
        const val MAX_BACKOFF_MS = 30 * 60_000L
        val ENTITIES = setOf("worker", "dependant", "nominee", "enrollment", "claim")
    }
}
