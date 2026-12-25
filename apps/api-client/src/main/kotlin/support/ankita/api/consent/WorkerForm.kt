package support.ankita.api.consent

import support.ankita.api.validation.FormRules

/** The form a field tech fills in: what goes to the server under which name, and whether it is complete. The same for a new form and for a correction. */
data class WorkerForm(
    val name: String = "",
    val phone: String = "",
    /** The worker has no mobile: they get a record all the same and sign in with a code from staff. */
    val noPhone: Boolean = false,
    val age: String = "",
    val term: String = "",
    val language: String = "",
    /** "yes": the worker says that they never registered with Ankita before. "no": they did, or are not sure. Empty: not asked. */
    val newHere: String = "",
) {
    val complete: Boolean get() = name.isNotBlank() && (noPhone || (phone.isNotBlank() && FormRules.phone(phone) == null)) && age.toIntOrNull() in AGES && term in TERMS

    fun fields(): List<Pair<String, String>> = buildList {
        add(NAME to name.trim())
        if (!noPhone) add(PHONE to phone)
        add(AGE to age)
        add(TERM to term)
        if (language.isNotBlank()) add(LANGUAGE to language)
        if (newHere.isNotBlank()) add(NEW_HERE to newHere)
    }

    companion object {
        const val NAME = "worker.full_name"
        const val PHONE = "worker.phone"
        const val AGE = "worker.age_declared"
        const val TERM = "enrollment.membership_term"
        const val LANGUAGE = "worker.preferred_language"
        const val NEW_HERE = "worker_says.new_here"
        const val CONSENT = "consent."

        /** How long the board's card is asked for. */
        val TERMS = listOf("1y", "5y")
        val AGES = 18..59

        fun of(value: (String) -> String?): WorkerForm = WorkerForm(
            name = value(NAME).orEmpty(),
            phone = value(PHONE).orEmpty().removePrefix("+91"),
            noPhone = value(PHONE).isNullOrBlank(),
            age = value(AGE).orEmpty(),
            term = value(TERM).orEmpty(),
            language = value(LANGUAGE).orEmpty(),
            newHere = value(NEW_HERE).orEmpty(),
        )

        /** The worker's yes, as fields of the form: which notice, in which language, and whether it was played or read out. */
        fun consent(notice: ConsentNotice, language: String, played: Boolean): List<Pair<String, String>> =
            ConsentNotice.PURPOSES.map { CONSENT + it to "given" } +
                listOf("consent.notice_version" to notice.version, "consent.language" to language, "consent.method" to "app_tap", "consent.heard" to if (played) "played" else "read_out")
    }
}
