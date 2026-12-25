package support.ankita.api.schemes

import support.ankita.api.model.SchemeChip
import java.time.LocalDate

/** The home-screen chip of one scheme. The app shows it as glyph + word (never colour alone) in the worker's language. */
enum class ChipKind { RENEWAL_DUE, CLAIM_IN_PROGRESS, ACTIVE, FAMILY, UNLOCKS_ON, CLAIMED, NOT_ELIGIBLE, UNKNOWN }

data class HomeChip(val chip: SchemeChip, val kind: ChipKind, val date: LocalDate?)

object SchemeChips {
    /** Money after the worker's death. The website and the iPhone app sort by the same codes. */
    fun isForFamily(schemeCode: String): Boolean = schemeCode.startsWith("DEATH_") || schemeCode.startsWith("FUNERAL_")

    /** Not a no: something is not written down, or the worker has stopped it. The website and the iPhone app sort by the same codes. */
    private val ASK_US = setOf("details_missing", "age_unknown", "card_date_missing", "paused")

    fun kindOf(c: SchemeChip): ChipKind = when (c.stateChip) {
        "renewal_due" -> ChipKind.RENEWAL_DUE
        "claim_in_progress" -> ChipKind.CLAIM_IN_PROGRESS
        // the worker is covered, but it is not theirs to ask for: the server takes this claim only from the nominee of a worker who has died
        "active" -> if (isForFamily(c.schemeCode)) ChipKind.FAMILY else ChipKind.ACTIVE
        "unlocks_on" -> ChipKind.UNLOCKS_ON
        "claimed" -> ChipKind.CLAIMED
        "not_eligible" -> if (c.reasonCode in ASK_US) ChipKind.UNKNOWN else ChipKind.NOT_ELIGIBLE
        else -> ChipKind.UNKNOWN
    }

    /** The worker can ask for it right now. A card that must be renewed soon is still a good card, so nobody waits with a claim until it is renewed. */
    fun canAsk(c: SchemeChip): Boolean = c.state == "active" && (c.stateChip == "active" || c.stateChip == "renewal_due") && !isForFamily(c.schemeCode)

    /** Date shown with the chip: unlock date, renewal date, or none. */
    fun dateOf(c: SchemeChip): LocalDate? = when (kindOf(c)) {
        ChipKind.UNLOCKS_ON -> c.unlocksOn
        ChipKind.RENEWAL_DUE -> c.renewalDueOn ?: c.validUntil
        else -> null
    }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    /**
     * Home order: things that need the worker first (renewal, claim), then usable schemes, then upcoming ones by
     * unlock date, then the rest. Stable within a group, so the server's order breaks ties.
     */
    fun forHome(chips: List<SchemeChip>): List<HomeChip> =
        chips.map { HomeChip(it, kindOf(it), dateOf(it)) }
            .sortedWith(compareBy<HomeChip>({ it.kind.ordinal }, { it.date ?: LocalDate.MAX }))
}
