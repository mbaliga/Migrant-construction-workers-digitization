package org.bocw.shared.enums

import org.bocw.shared.text.TextNormalizer

enum class Trade(override val code: String) : Coded {
    MASON("mason"), CARPENTER("carpenter"), CENTRING_WORKER("centring_worker"), PAINTER("painter"),
    ELECTRICIAN("electrician"), PLUMBER("plumber"), CONSTRUCTION_LABOURER("construction_labourer"), OTHER("other");

    companion object {
        fun fromCode(code: String?): Trade? = entries.byCode(code)

        /**
         * Maps Form XXVII item 10 free text (English, Hindi/Telugu transliterations, Telugu script) to the fixed list.
         * Blank input gives null. Text that matches nothing becomes [OTHER] with `recognised = false`;
         * known out-of-list trades (welder, driver, ...) become [OTHER] with `recognised = true`.
         */
        fun match(text: String?): TradeMatch? {
            if (text == null) return null
            val key = TextNormalizer.lookupKey(text)
            if (key.isEmpty()) return null
            val compact = key.replace(" ", "")
            entries.firstOrNull { it.code.replace("_", "") == compact }?.let { return TradeMatch(it, true) }
            val padded = " $key "
            // Order matters: helpers are labourers whatever trade they assist; shuttering is centring, not carpentry.
            for ((trade, words) in RULES) {
                if (words.any { w -> padded.contains(" $w ") || (w.length >= 5 && compact.contains(w.replace(" ", ""))) }) {
                    return TradeMatch(trade, true)
                }
            }
            return if (OTHER_KNOWN.any { padded.contains(" $it ") }) TradeMatch(OTHER, true) else TradeMatch(OTHER, false)
        }

        fun normalise(text: String?): Trade? = match(text)?.trade

        private val RULES: List<Pair<Trade, List<String>>> = listOf(
            CONSTRUCTION_LABOURER to listOf("helper", "assistant", "హెల్పర్"),
            CENTRING_WORKER to listOf(
                "centring", "centering", "centrings", "shuttering", "shutter", "sentering", "formwork", "form work",
                "సెంటరింగ్", // sentering
            ),
            ELECTRICIAN to listOf(
                "electrician", "electric", "electrical", "wireman", "wiring", "lineman", "electricity",
                "ఎలక్ట్రీషియన్",
            ),
            PLUMBER to listOf(
                "plumber", "plumbing", "pipe fitter", "pipefitter", "pipe fitting", "nalla", "sanitary",
                "ప్లంబర్",
            ),
            PAINTER to listOf(
                "painter", "painting", "paint", "polish", "whitewash", "whitewashing", "colour", "color", "putty",
                "పెయింటర్",
            ),
            CARPENTER to listOf(
                "carpenter", "carpentry", "badhai", "barhai", "vaddrangi", "vadrangi", "vaddranga", "wood worker",
                "woodworker", "tarkhan", "furniture",
                "వడ్డ్రంగి", "వడ్రంగి",
            ),
            MASON to listOf(
                "mason", "masonry", "mistri", "mistry", "mestri", "meastri", "maistry", "raj mistri", "rajmistri",
                "bricklayer", "brick layer", "brick work", "bricklaying", "tapi", "tapi mestri", "plastering",
                "plaster", "tiles", "tile layer", "tile fitter",
                "తాపీ", "మేస్త్రి", "మేస్త్రీ",
            ),
            CONSTRUCTION_LABOURER to listOf(
                "labourer", "laborer", "labour", "labor", "labourers", "coolie", "cooli", "kuli", "kooli", "mazdoor",
                "majdoor", "mazdur", "beldar", "daily wage", "daily wager", "wage worker", "unskilled", "construction worker",
                "construction labour", "building worker", "building labour", "general labour", "coolie work",
                "కూలీ", "కూలి", "కార్మికుడు",
            ),
        )

        private val OTHER_KNOWN = listOf(
            "welder", "welding", "driver", "operator", "crane", "fitter", "supervisor", "security", "watchman",
            "mechanic", "cook", "cleaner", "sweeper", "gardener", "other", "others", "miscellaneous",
        )
    }
}

data class TradeMatch(val trade: Trade, val recognised: Boolean)
