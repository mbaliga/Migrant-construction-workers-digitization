package org.bocw.platform.voice

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.bocw.platform.common.ApiException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

/** One row of `tts_phrase`. */
data class Phrase(val phraseId: String, val lang: String, val text: String, val paramsSchema: Map<String, String>, val version: Int, val needsReview: Boolean, val source: String)

/**
 * The phrase catalog and the renderer of phrase templates. Parameters are limited to NON-PII types (V75 `tts_params_schema_ok`), validated
 * here and canonicalised so equal requests share one cached clip:
 *  - `date` ISO yyyy-MM-dd (1990..2200), `number` and `amount_inr` non-negative integers,
 *  - `scheme_code`, `reason_code`, `state_chip` known codes, spoken as their own catalog phrase (`scheme.<CODE>`, `reason.<code>`, `state.<chip>`).
 * Call inside a transaction (the catalog is readable in every RLS context).
 */
@Component
class PhraseCatalog(private val named: NamedParameterJdbcTemplate, private val mapper: ObjectMapper) {
    companion object {
        val PARAM_TYPES = setOf("date", "number", "amount_inr", "scheme_code", "reason_code", "state_chip")
        val STATE_CHIPS = setOf("active", "unlocks_on", "claim_in_progress", "renewal_due", "not_eligible", "claimed")
        val REASON_CODES = setOf(
            "active", "active_unlocked", "unlock_wait", "unlock_member", "unlock_age", "pending_approval", "no_registration", "lapsed", "deceased",
            "age_exceeded", "age_unknown", "no_nominee", "details_missing", "card_date_missing", "no_dependant", "paused", "condition_not_met", "no_rule", "claimed",
        )
        val PHRASE_ID = Regex("^[a-z][a-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        val LANG = Regex("^[a-z]{2,3}$")
        private val PLACEHOLDER = Regex("\\{([a-z][a-z0-9_]*)}")
        private val SCHEME_CODE = Regex("^[A-Z][A-Z0-9_]{1,39}$")
        private val EN_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)
        private val NUM_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")

        fun invalid(field: String, code: String) =
            ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to field, "code" to code))))
    }

    private val columns = "phrase_id, lang, text, params_schema::text, version, needs_review, source"
    private val select = "SELECT $columns FROM tts_phrase"

    private fun map(rs: java.sql.ResultSet): Phrase {
        val schema = mapper.readTree(rs.getString(4)).fields().asSequence().associate { it.key to it.value.asText() }
        return Phrase(rs.getString(1), rs.getString(2), rs.getString(3), schema, rs.getInt(5), rs.getBoolean(6), rs.getString(7))
    }

    fun find(phraseId: String, lang: String): Phrase? =
        named.query("$select WHERE phrase_id = :p AND lang = :l AND deleted_at IS NULL", mapOf("p" to phraseId, "l" to lang)) { rs, _ -> map(rs) }.firstOrNull()

    /** [lang], else English. */
    fun findOrEnglish(phraseId: String, lang: String): Phrase? = find(phraseId, lang) ?: if (lang != "en") find(phraseId, "en") else null

    /** Live phrases of [lang] changed after [since] (all when null), oldest change first. */
    fun changedSince(lang: String, since: java.time.Instant?, limit: Int): List<Pair<Phrase, java.time.Instant>> = named.query(
        "SELECT $columns, updated_at FROM tts_phrase WHERE lang = :l AND deleted_at IS NULL AND (CAST(:since AS timestamptz) IS NULL OR updated_at > :since) ORDER BY updated_at, phrase_id LIMIT :lim",
        mapOf("l" to lang, "since" to since?.let { java.sql.Timestamp.from(it) }, "lim" to limit),
    ) { rs, _ -> map(rs) to rs.getTimestamp(8).toInstant() }

    /** Every live phrase without parameters (what can be pre-rendered), with its language. */
    fun staticPhrases(langs: Collection<String>): List<Phrase> = named.query(
        "$select WHERE deleted_at IS NULL AND params_schema = '{}'::jsonb AND lang IN (:langs) ORDER BY phrase_id, lang", mapOf("langs" to langs),
    ) { rs, _ -> map(rs) }

    /**
     * Validates [params] against [phrase]'s schema (every declared parameter required, nothing else allowed) and returns them canonicalised
     * (sorted keys, normalised values). 422 with field `params.<name>` otherwise.
     */
    fun canonicalParams(phrase: Phrase, params: JsonNode?): java.util.SortedMap<String, String> {
        val given = params?.takeIf { !it.isNull } ?: mapper.createObjectNode()
        if (!given.isObject) throw invalid("params", "params.not_an_object")
        val out = java.util.TreeMap<String, String>()
        given.fieldNames().forEach { if (it !in phrase.paramsSchema) throw invalid("params.$it", "params.unknown") }
        for ((name, type) in phrase.paramsSchema) {
            val v = given.get(name)?.takeIf { it.isValueNode && !it.isNull } ?: throw invalid("params.$name", "params.required")
            out[name] = normalise(name, type, v)
        }
        return out
    }

    private fun normalise(name: String, type: String, v: JsonNode): String {
        val text = v.asText().trim()
        fun bad(): Nothing = throw invalid("params.$name", "params.invalid_$type")
        return when (type) {
            "date" -> runCatching { LocalDate.parse(text) }.getOrNull()?.takeIf { it.year in 1990..2200 }?.toString() ?: bad()
            "number" -> text.toLongOrNull()?.takeIf { it in 0..1_000_000_000L }?.toString() ?: bad()
            "amount_inr" -> text.toLongOrNull()?.takeIf { it in 0..100_000_000L }?.toString() ?: bad()
            "scheme_code" -> text.takeIf { SCHEME_CODE.matches(it) && find("scheme.$it", "en") != null } ?: bad()
            "reason_code" -> text.takeIf { it in REASON_CODES } ?: bad()
            "state_chip" -> text.takeIf { it in STATE_CHIPS } ?: bad()
            else -> bad()
        }
    }

    /** The text to speak: placeholders replaced by the rendered parameters. */
    fun render(phrase: Phrase, params: Map<String, String>): String = PLACEHOLDER.replace(phrase.text) { m ->
        val name = m.groupValues[1]
        val value = params[name] ?: return@replace ""
        when (phrase.paramsSchema[name]) {
            // PLACEHOLDER: te/hi read dates as digits (dd-MM-yyyy); native month names need review with the NGO
            "date" -> LocalDate.parse(value).let { if (phrase.lang == "en") EN_DATE.format(it) else NUM_DATE.format(it) }
            "scheme_code" -> findOrEnglish("scheme.$value", phrase.lang)?.text ?: value
            "reason_code" -> findOrEnglish("reason.$value", phrase.lang)?.text ?: value
            "state_chip" -> findOrEnglish("state.$value", phrase.lang)?.text ?: value
            else -> value
        }
    }.trim()

    /** Canonical form of params for the cache key: `k=v&k2=v2` over sorted keys. */
    fun canonicalString(params: Map<String, String>): String = params.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" }
}
