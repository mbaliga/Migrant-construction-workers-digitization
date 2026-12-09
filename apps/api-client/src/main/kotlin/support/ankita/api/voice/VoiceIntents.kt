package support.ankita.api.voice

/**
 * Small fixed intent set for spoken questions (plan §6.5: my_schemes, claim_status, renewal, call_ngo, plus
 * nominee and help). Matching runs on the phone over the on-device speech-to-text result, so the question audio never
 * leaves the phone for these; the server `/v1/voice/queries` path is the fallback for languages the phone cannot
 * transcribe. Keywords: English, romanised and native-script Telugu and Hindi (machine placeholders, TODO review).
 */
enum class VoiceIntent { MY_SCHEMES, SCHOLARSHIP, CLAIM_STATUS, RENEWAL, NOMINEE, CALL_NGO, UNKNOWN }

object VoiceIntents {
    private val KEYWORDS: List<Pair<VoiceIntent, List<String>>> = listOf(
        VoiceIntent.SCHOLARSHIP to listOf("scholarship", "school", "education", "chaduvu", "విద్య", "స్కాలర్", "छात्रवृत्ति", "पढ़ाई", "स्कॉलरशिप"),
        VoiceIntent.CLAIM_STATUS to listOf("claim", "money", "paid", "payment", "dabbu", "డబ్బు", "క్లెయిమ్", "दावा", "पैसा", "भुगतान"),
        VoiceIntent.RENEWAL to listOf("renew", "renewal", "expire", "card valid", "పునరుద్ధరణ", "రెన్యూ", "नवीनीकरण", "रिन्यू"),
        VoiceIntent.NOMINEE to listOf("nominee", "nominate", "నామినీ", "नामांकित", "नॉमिनी"),
        VoiceIntent.CALL_NGO to listOf("call", "help", "phone", "complain", "grievance", "సహాయం", "ఫోన్", "फोन", "मदद", "शिकायत"),
        VoiceIntent.MY_SCHEMES to listOf("scheme", "benefit", "eligible", "pathakam", "పథకం", "పథకాలు", "योजना", "लाभ"),
    )

    fun match(transcript: String): VoiceIntent {
        val t = transcript.lowercase()
        if (t.isBlank()) return VoiceIntent.UNKNOWN
        return KEYWORDS.firstOrNull { (_, words) -> words.any { it in t } }?.first ?: VoiceIntent.UNKNOWN
    }
}
