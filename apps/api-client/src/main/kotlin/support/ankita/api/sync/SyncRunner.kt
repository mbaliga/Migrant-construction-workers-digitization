package support.ankita.api.sync

import support.ankita.api.BocwApi

/** One tech sync pass: push queued edits first (so the pull returns their results), then pull until caught up. */
class SyncRunner(private val api: BocwApi, private val queue: OpQueue, private val mirror: LocalMirror) {
    data class Result(val push: PushOutcome, val pagesPulled: Int, val changesPulled: Int)

    /** [onPushed] hears about every batch at once, so that a refusal is known even when the pull after it fails. */
    suspend fun runOnce(maxPages: Int = 500, onPushed: (PushOutcome) -> Unit = {}): Result {
        var outcome = PushOutcome(stillQueued = queue.size())
        while (true) {
            val batch = queue.nextBatch()
            if (batch.isEmpty()) break
            val results = try {
                api.push(batch.map { it.toWire() }).results
            } catch (e: Exception) {
                queue.onTransportFailure(batch)
                throw e
            }
            val o = queue.onPushed(batch, results)
            onPushed(o)
            outcome = PushOutcome(outcome.applied + o.applied, outcome.conflicts + o.conflicts, outcome.rejected + o.rejected, o.stillQueued)
            if (o.applied.isEmpty() && o.conflicts.isEmpty() && o.rejected.isEmpty()) break // all backed off
        }
        var pages = 0
        var changes = 0
        while (pages < maxPages) {
            val from = mirror.cursor
            val page = api.sync(from)
            mirror.apply(page)
            pages++
            changes += page.changes.size
            if (!page.hasMore || mirror.cursor == from) break // never ask for the same page again and again
        }
        return Result(outcome, pages, changes)
    }
}
