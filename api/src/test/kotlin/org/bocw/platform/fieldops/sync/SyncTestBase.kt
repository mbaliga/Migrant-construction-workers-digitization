package org.bocw.platform.fieldops.sync

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID
import org.bocw.platform.enrollment.EnrollmentTestBase
import org.bocw.shared.id.Uuid7
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders

abstract class SyncTestBase : EnrollmentTestBase() {
    fun newOpId(): String = Uuid7.generate()

    /** PATCH with the version in the If-Match header instead of the body. */
    fun patchIfMatch(path: String, token: String, ifMatch: String, body: Any): MvcResult = mvc.perform(
        MockMvcRequestBuilders.patch(path).contentType(MediaType.APPLICATION_JSON).header("Authorization", "Bearer $token").header("If-Match", ifMatch).content(mapper.writeValueAsString(body)),
    ).andReturn()

    /** Pulls every page for [token] from [since]; returns the changes and the last cursor. */
    fun pullAll(token: String, since: String? = null, limit: Int = 100): Pair<List<JsonNode>, String> {
        val out = mutableListOf<JsonNode>()
        var cursor = since
        while (true) {
            val r = (if (cursor == null) get("/v1/sync", token, "limit" to "$limit") else get("/v1/sync", token, "since" to cursor, "limit" to "$limit")).expect(200).body()
            out += r["changes"].toList()
            cursor = r["next_cursor"].asText()
            if (!r["has_more"].asBoolean()) return out to cursor
        }
    }

    fun List<JsonNode>.ids(entity: String): List<String> = filter { it["entity"].asText() == entity }.map { it["id"].asText() }

    fun worker(tech: Tech, extra: Map<String, Any?> = emptyMap()): UUID = workerId(createWorker(tech, workerBody(extra = extra)))

    fun openConflicts(entityId: UUID): List<Map<String, Any?>> = owner.queryForList("SELECT * FROM conflict_review WHERE entity_id = ? ORDER BY created_at", entityId)
}
