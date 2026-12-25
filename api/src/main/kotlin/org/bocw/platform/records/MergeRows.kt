package org.bocw.platform.records

import org.bocw.shared.text.TextNormalizer

/** One person after merging: the best known facts and every camp they were seen at. */
class CampWorker(
    val refs: List<String>, val district: String, val name: String, val phone: String?, val village: String?, val camps: List<Camp>,
    val receiptNo: String?, val registrationNo: String?, val status: CardStatus, val received: CardReceived, val renewal: Boolean,
    val eshram: Boolean?, val pmsby: Boolean?, val healthScreening: Boolean?,
    /** `registration_clash`, `registration_odd`: what the office has to look at. */
    val checks: Set<String> = emptySet(),
)

/** [doubtful]: pairs that may be one person but are not alike enough to join, for the office to look at. [clashes]: one registration number on different people. */
class Merged(val workers: List<CampWorker>, val doubtful: List<Pair<String, String>>, val clashes: List<List<String>>)

/**
 * Joins the lines that are the same person. Lines are joined on the registration number, on name and mobile, or on name and receipt, and
 * only when the names agree: joining two people would show one of them the other's record, which is worse than leaving somebody listed twice.
 */
object MergeRows {
    fun merge(rows: List<CampRow>): Merged {
        val parent = IntArray(rows.size) { it }
        fun root(i: Int): Int { var x = i; while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }; return x }
        fun join(a: Int, b: Int) { val (x, y) = root(a) to root(b); if (x != y) parent[maxOf(x, y)] = minOf(x, y) }
        val names = rows.map { TextNormalizer.nameForBlindIndex(it.name) }
        val regs = rows.map { r -> r.registrationNo?.let(Registration::key) }

        /** Joins lines that share [key]: every line with the first line of each group of agreeing names. Returns the groups that disagree. */
        fun byKey(key: (Int) -> String?): List<List<Int>> {
            val apart = ArrayList<List<Int>>()
            for (same in rows.indices.groupBy(key).filterKeys { it != null }.values) {
                val heads = ArrayList<Int>()
                for (i in same) {
                    val head = heads.firstOrNull { samePerson(names[it], names[i]) }
                    if (head != null) join(head, i) else heads += i
                }
                if (heads.size > 1) apart += heads
            }
            return apart
        }

        val clash = byKey { regs[it] }
        byKey { i -> rows[i].phone?.let { "$it|${names[i]}" } }
        byKey { i -> rows[i].receiptNo?.takeIf { it.length >= 5 }?.let { "$it|${names[i]}" } }

        // a number that sits on people with different names proves nothing about either: neither keeps it as a way in
        val groups = rows.indices.groupBy(::root).values
        // a number that does not fit the pattern joins nobody, so two people with it are only seen here
        val odd = groups.flatMap { g -> g.mapNotNull { rows[it].registrationNo?.let(Registration::signInKey) }.distinct() }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        val inDoubt = clash.flatMap { heads -> heads.map { regs[it]!! } }.toSet() + odd
        val workers = groups.map { g -> person(g.map { rows[it] }, inDoubt) }

        // same mobile, similar names, not joined: possibly one person spelled two ways, possibly a brother
        val doubtful = ArrayList<Pair<String, String>>()
        groups.filter { rows[it[0]].phone != null }.groupBy { rows[it[0]].phone }.values.filter { it.size > 1 }.forEach { same ->
            for (i in same.indices) for (j in i + 1 until same.size) {
                val (a, b) = same[i][0] to same[j][0]
                if (alike(names[a], names[b]) >= 0.85) doubtful += rows[a].ref to rows[b].ref
            }
        }
        return Merged(workers, doubtful, clash.map { h -> h.map { rows[it].ref } })
    }

    private fun person(lines: List<CampRow>, inDoubt: Set<String>): CampWorker {
        // the line with the most settled card speaks for the person; among equals the latest camp
        val byRank = lines.sortedWith(compareBy<CampRow> { it.status.ordinal }.thenByDescending { it.camp.date })
        val best = byRank.first()
        val registration = byRank.mapNotNull { it.registrationNo }.filter { Registration.signInKey(it) !in inDoubt }
            .let { all -> all.firstOrNull { Registration.isOne(it) } ?: all.firstOrNull() }
        fun yes(pick: (CampRow) -> Boolean?) = lines.mapNotNull(pick).let { v -> if (v.isEmpty()) null else v.any { it } }
        return CampWorker(
            refs = lines.map { it.ref }, district = best.district,
            name = lines.map { it.name }.groupingBy { it }.eachCount().entries.sortedWith(compareBy({ -it.value }, { -it.key.length }, { it.key })).first().key,
            phone = byRank.firstNotNullOfOrNull { it.phone }, village = byRank.firstNotNullOfOrNull { it.village },
            camps = lines.map { it.camp }.distinctBy { Triple(it.date, it.site?.lowercase(), it.district) }.sortedWith(compareBy(nullsLast()) { it.date }),
            receiptNo = byRank.firstNotNullOfOrNull { it.receiptNo }, registrationNo = registration, status = best.status,
            received = when { lines.any { it.received == CardReceived.YES } -> CardReceived.YES; lines.any { it.received == CardReceived.NO } -> CardReceived.NO; else -> CardReceived.UNKNOWN },
            renewal = lines.any { it.renewal }, eshram = yes { it.eshram }, pmsby = yes { it.pmsby }, healthScreening = yes { it.healthScreening },
            checks = buildSet {
                if (lines.any { l -> l.registrationNo?.let(Registration::signInKey)?.let { it in inDoubt } == true }) add("registration_clash")
                if (registration != null && !Registration.isOne(registration)) add("registration_odd")
            },
        )
    }

    /** Names agree when they are nearly the same letters, or one is the other with a part left out or shortened ("K Ramesh", "Ramesh Kumar K"). */
    fun samePerson(a: String, b: String): Boolean {
        if (a == b) return true
        if (alike(a, b) >= 0.8) return true
        val (short, long) = listOf(a, b).map { it.split(' ').filter { p -> p.isNotEmpty() } }.sortedBy { it.size }
        val left = long.toMutableList()
        var whole = 0
        for (p in short) {
            val hit = left.firstOrNull { it == p || (p.length >= 5 && alike(it, p) >= 0.8) } ?: left.firstOrNull { it[0] == p[0] && (p.length == 1 || it.length == 1) } ?: return false
            if (hit.length > 1 && p.length > 1) whole++
            left -= hit
        }
        return whole > 0
    }

    /** 1.0 for the same letters, 0.0 for nothing in common. Spaces do not count. */
    fun alike(a: String, b: String): Double {
        val (x, y) = a.replace(" ", "") to b.replace(" ", "")
        val longest = maxOf(x.length, y.length)
        return if (longest == 0) 0.0 else 1.0 - CampSheet.distance(x, y).toDouble() / longest
    }
}
