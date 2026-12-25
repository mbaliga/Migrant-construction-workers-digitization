package support.ankita.api.consent

import kotlinx.serialization.Serializable
import support.ankita.api.ApiJson

/** The notice a worker hears before a form is filled in (made by apps/tools/consent_notice.py). [version] is stored with every yes. */
@Serializable
data class ConsentNotice(val version: String, val languages: List<Text>) {
    @Serializable
    data class Text(
        val code: String,
        val name: String,
        val voices: List<String>,
        val rtl: Boolean,
        val reviewed: Boolean,
        val title: String,
        val ask: String,
        val yes: String,
        val no: String,
        val parts: List<Part>,
    ) {
        /** Every line in order; true for a heading. */
        val rows: List<Pair<String, Boolean>> get() = listOf(title to true) + parts.flatMap { p -> listOfNotNull(p.heading?.let { it to true }) + p.lines.map { it to false } }

        /** All of it in the order it is read out, the question last. */
        val spoken: List<String> get() = rows.map { it.first } + ask
    }

    @Serializable
    data class Part(val heading: String? = null, val lines: List<String>)

    companion object {
        /** What the yes covers: a record at Ankita, and being told about benefits. The notice says both. */
        val PURPOSES = listOf("enrollment", "benefit_tracking")

        fun parse(text: String): ConsentNotice = ApiJson.decodeFromString(serializer(), text)
    }
}
