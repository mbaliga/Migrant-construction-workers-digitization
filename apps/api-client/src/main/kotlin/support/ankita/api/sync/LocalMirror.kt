package support.ankita.api.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import support.ankita.api.model.SyncChange
import support.ankita.api.model.SyncPage

/** One synced row: the server's current state of an entity in the tech's region. */
@Serializable
data class MirrorRow(val id: String, val version: Int? = null, val regionId: String? = null, val data: JsonObject = JsonObject(emptyMap())) {
    fun str(key: String): String? = (data[key] as? JsonPrimitive)?.contentOrNull
}

@Serializable
data class MirrorSnapshot(
    val cursor: String? = null,
    val serverTime: String? = null,
    val entities: Map<String, Map<String, MirrorRow>> = emptyMap(),
    /** Whose copy this is: the tech and their districts. */
    val owner: String? = null,
)

interface MirrorStore {
    fun load(): MirrorSnapshot
    fun save(snapshot: MirrorSnapshot)
}

class InMemoryMirrorStore : MirrorStore {
    private var s = MirrorSnapshot()
    override fun load() = s
    override fun save(snapshot: MirrorSnapshot) { s = snapshot }
}

/**
 * The tech's offline copy of `GET /v1/sync` (docs/sync.md): applies pages in order (upsert = current state,
 * delete = tombstone), keeps the opaque cursor, and answers local searches. An initial page set replaces the
 * whole mirror only once the last page arrived, so an interrupted snapshot never leaves a half-empty list.
 */
class LocalMirror(private val store: MirrorStore) {
    private val lock = Any()
    private var snapshot: MirrorSnapshot = store.load()
    private var building: MutableMap<String, MutableMap<String, MirrorRow>>? = null
    private var buildingCursor: String? = null

    /** Cursor for the next pull. Mid-snapshot it is the in-memory page cursor; after a restart the snapshot starts over. */
    val cursor: String? get() = synchronized(lock) { if (building != null) buildingCursor else snapshot.cursor }
    val serverTime: String? get() = synchronized(lock) { snapshot.serverTime }

    /** Another tech on this phone, or the same one in another district, starts with an empty copy and from the beginning. */
    fun keepFor(techId: String, regionIds: List<String>) = synchronized(lock) {
        val owner = techId + "|" + regionIds.sorted().joinToString(",")
        if (snapshot.owner == owner) return@synchronized
        building = null
        buildingCursor = null
        snapshot = MirrorSnapshot(owner = owner)
        store.save(snapshot)
    }

    fun rows(entity: String): Collection<MirrorRow> = synchronized(lock) { snapshot.entities[entity]?.values ?: emptyList() }

    fun get(entity: String, id: String): MirrorRow? = synchronized(lock) { snapshot.entities[entity]?.get(id) }

    fun apply(page: SyncPage) = synchronized(lock) {
        // The server marks only the first page `initial` (no `since` was sent); the pages after it belong to the same snapshot.
        if (page.initial || building != null) {
            val target = building ?: HashMap<String, MutableMap<String, MirrorRow>>().also { building = it }
            page.changes.forEach { applyChange(target, it) }
            if (!page.hasMore) {
                snapshot = MirrorSnapshot(page.nextCursor, page.serverTime, target.mapValues { it.value.toMap() }, snapshot.owner)
                building = null
                buildingCursor = null
                store.save(snapshot)
            } else {
                // Keep paging in memory; nothing is persisted until the snapshot is complete.
                buildingCursor = page.nextCursor
            }
            return@synchronized
        }
        val target = snapshot.entities.mapValues { it.value.toMutableMap() }.toMutableMap()
        page.changes.forEach { applyChange(target, it) }
        snapshot = MirrorSnapshot(page.nextCursor, page.serverTime, target.mapValues { it.value.toMap() }, snapshot.owner)
        store.save(snapshot)
    }

    /** Local edit made offline (queued as a push op): reflect it immediately in the mirror. */
    fun patchLocal(entity: String, id: String, patch: JsonObject) = synchronized(lock) {
        val rows = snapshot.entities[entity] ?: return@synchronized
        val row = rows[id] ?: return@synchronized
        val updated = row.copy(data = JsonObject(row.data + patch))
        snapshot = snapshot.copy(entities = snapshot.entities + (entity to (rows + (id to updated))))
        store.save(snapshot)
    }

    /** A record that was hidden from this phone; the next sync brings the server's word for it. */
    fun removeLocal(entity: String, id: String) = synchronized(lock) {
        val rows = snapshot.entities[entity] ?: return@synchronized
        if (id in rows) {
            snapshot = snapshot.copy(entities = snapshot.entities + (entity to rows - id))
            store.save(snapshot)
        }
    }

    /** The copy may say something that the server does not: it stays in sight, and the next sync fetches everything again. */
    fun fetchAgain() = synchronized(lock) {
        building = null
        buildingCursor = null
        snapshot = snapshot.copy(cursor = null)
        store.save(snapshot)
    }

    fun reset() = synchronized(lock) {
        snapshot = MirrorSnapshot()
        building = null
        buildingCursor = null
        store.save(snapshot)
    }

    private fun applyChange(target: MutableMap<String, MutableMap<String, MirrorRow>>, c: SyncChange) {
        val rows = target.getOrPut(c.entity) { HashMap() }
        if (c.op == "delete") rows.remove(c.id)
        else rows[c.id] = MirrorRow(c.id, c.version, c.regionId, c.data ?: JsonObject(emptyMap()))
    }

    /**
     * Worker search on the phone: every word of the query must match the name (case-insensitive, any position),
     * the Aadhaar last four, the district or the trade. Deleted workers are already gone from the mirror.
     */
    fun searchWorkers(query: String, limit: Int = 100): List<MirrorRow> {
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        val all = rows("worker")
        val hits = if (words.isEmpty()) all.toList() else all.filter { r ->
            val hay = listOfNotNull(r.str("full_name"), r.str("aadhaar_last4"), r.str("present_district"), r.str("trade"))
                .joinToString(" ").lowercase()
            words.all { it in hay }
        }
        return hits.sortedBy { it.str("full_name")?.lowercase() ?: "" }.take(limit)
    }
}
