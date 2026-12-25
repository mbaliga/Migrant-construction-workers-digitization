package org.bocw.platform.identity

import java.util.Locale

/**
 * The SMS with a sign-in code: who sends it, the code, how long it works, and to tell nobody, in the language the app or page was in.
 * Each fits one part of an SMS (70 letters outside the Latin script). In India the wording has to be registered with the telecom companies before
 * a real sender may use it, one entry for each language. All but the English one are drafts that no native speaker has checked.
 */
object SignInSms {
    private val TEXTS = mapOf(
        "en" to "Ankita: your code is %s. It works for %d minutes. Tell no one.",
        "te" to "అంకిత: మీ కోడ్ %s. %d నిమిషాలు పనిచేస్తుంది. ఎవరికీ చెప్పకండి.",
        "hi" to "अंकिता: आपका कोड %s है। %d मिनट चलेगा। किसी को न बताएं।",
        "ur" to "انکیتا: آپ کا کوڈ %s ہے۔ %d منٹ چلے گا۔ کسی کو نہ بتائیں۔",
        "or" to "ଅଙ୍କିତା: ଆପଣଙ୍କ କୋଡ୍ %s। %d ମିନିଟ ଚାଲିବ। କାହାକୁ କୁହନ୍ତୁ ନାହିଁ।",
        "bho" to "अंकिता: राउर कोड %s ह। %d मिनट चली। केहू के मत बताईं।",
        "kn" to "ಅಂಕಿತಾ: ನಿಮ್ಮ ಕೋಡ್ %s. %d ನಿಮಿಷ ಕೆಲಸ ಮಾಡುತ್ತೆ. ಯಾರಿಗೂ ಹೇಳಬೇಡಿ.",
        "ta" to "அங்கிதா: கோட் %s. %d நிமிடம் செல்லும். யாரிடமும் சொல்லாதீர்கள்.",
    )
    val LANGUAGES: Set<String> = TEXTS.keys

    /** @param acceptLanguage what the app or page sends along: its own language first. */
    fun text(code: String, minutes: Long, acceptLanguage: String?): String = TEXTS.getValue(language(acceptLanguage)).format(Locale.ROOT, code, minutes)

    private fun language(acceptLanguage: String?): String {
        if (acceptLanguage.isNullOrBlank()) return "en"
        return runCatching { Locale.LanguageRange.parse(acceptLanguage) }.getOrDefault(emptyList())
            .sortedByDescending { it.weight }.map { it.range.lowercase().substringBefore('-') }.firstOrNull { it in TEXTS } ?: "en"
    }
}
