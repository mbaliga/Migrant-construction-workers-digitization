package support.ankita.api.schemes

import support.ankita.api.model.SchemeChip
import java.time.LocalDate

/** The home-screen chip of one scheme. The app shows it as glyph + word (never colour alone) in the worker's language. */
enum class ChipKind { RENEWAL_DUE, CLAIM_IN_PROGRESS, ACTIVE, UNLOCKS_ON, CLAIMED, NOT_ELIGIBLE, UNKNOWN }

data class HomeChip(val chip: SchemeChip, val kind: ChipKind, val date: LocalDate?)

object SchemeChips {
    fun kindOf(c: SchemeChip): ChipKind = when (c.stateChip) {
        "renewal_due" -> ChipKind.RENEWAL_DUE
        "claim_in_progress" -> ChipKind.CLAIM_IN_PROGRESS
        "active" -> ChipKind.ACTIVE
        "unlocks_on" -> ChipKind.UNLOCKS_ON
        "claimed" -> ChipKind.CLAIMED
        "not_eligible" -> ChipKind.NOT_ELIGIBLE
        else -> ChipKind.UNKNOWN
    }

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
