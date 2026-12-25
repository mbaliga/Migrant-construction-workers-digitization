package support.ankita.api.voice

/**
 * Small fixed intent set for spoken questions (plan §6.5: my_schemes, claim_status, renewal, call_ngo, plus
 * nominee and help). Matching runs on the phone over the on-device speech-to-text result, so the question audio never
 * leaves the phone for these; the server `/v1/voice/queries` path is the fallback for languages the phone cannot
 * transcribe. Keywords: English, romanised, and the eight languages in their own script, as in the iPhone app (not checked by native speakers yet).
 */
enum class VoiceIntent { MY_SCHEMES, SCHOLARSHIP, CLAIM_STATUS, RENEWAL, NOMINEE, CALL_NGO, UNKNOWN }

object VoiceIntents {
    private val KEYWORDS: List<Pair<VoiceIntent, List<String>>> = listOf(
        VoiceIntent.SCHOLARSHIP to listOf("scholarship", "school", "education", "chaduvu", "విద్య", "స్కాలర్", "छात्रवृत्ति", "पढ़ाई", "स्कॉलरशिप", "स्कूल", "చదువు", "స్కూల్", "اسکول", "پڑھائی", "ସ୍କୁଲ", "ପାଠ", "ಸ್ಕೂಲ್", "ಶಾಲೆ", "ಓದು", "ஸ்கூல்", "படிப்பு", "பள்ளி"),
        VoiceIntent.CLAIM_STATUS to listOf("claim", "money", "paid", "payment", "dabbu", "డబ్బు", "క్లెయిమ్", "दावा", "पैसा", "भुगतान", "अर्जी", "क्लेम", "درخواست", "کلیم", "پیس", "ଦରଖାସ୍ତ", "କ୍ଲେମ", "ଟଙ୍କା", "ಅರ್ಜಿ", "ಕ್ಲೈಮ್", "ದುಡ್ಡು", "மனு", "க்ளைம்", "பணம்"),
        VoiceIntent.RENEWAL to listOf("renew", "renewal", "expire", "card valid", "పునరుద్ధరణ", "రెన్యూ", "नवीनीकरण", "रिन्यू", "तारीख", "తేదీ", "رینیو", "تاریخ", "ତାରିଖ", "ରିନ୍ୟୁ", "ರಿನ್ಯೂ", "ತಾರೀಕು", "புதுப்பி", "தேதி"),
        VoiceIntent.NOMINEE to listOf("nominee", "nominate", "నామినీ", "नामांकित", "नॉमिनी", "نامنی", "ନୋମିନି", "ನಾಮಿನಿ", "நாமினி"),
        VoiceIntent.CALL_NGO to listOf("call", "help", "phone", "complain", "grievance", "సహాయం", "ఫోన్", "फोन", "मदद", "शिकायत", "فون", "مدد", "شکایت", "ଫୋନ", "ସାହାଯ୍ୟ", "ಫೋನ್", "ಸಹಾಯ", "போன்", "உதவி"),
        VoiceIntent.MY_SCHEMES to listOf("scheme", "benefit", "eligible", "pathakam", "పథకం", "పథకాలు", "योजना", "लाभ", "फायद", "اسکیم", "فائد", "ସୁବିଧା", "ଯୋଜନା", "ಸವಲತ್ತು", "ಯೋಜನೆ", "சலுகை", "திட்டம்"),
    )

    fun match(transcript: String): VoiceIntent {
        val t = transcript.lowercase()
        if (t.isBlank()) return VoiceIntent.UNKNOWN
        return KEYWORDS.firstOrNull { (_, words) -> words.any { it in t } }?.first ?: VoiceIntent.UNKNOWN
    }
}
