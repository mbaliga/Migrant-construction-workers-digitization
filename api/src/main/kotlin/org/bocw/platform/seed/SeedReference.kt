package org.bocw.platform.seed

import java.util.SplittableRandom
import java.util.UUID

/** Static reference data for the synthetic dataset. Everything here is invented or public geography; nothing is personal data. */
object SeedReference {
    class District(val name: String, val weight: Double, val lat: Double, val lng: Double, val tribalShare: Double = 0.0) {
        val regionId: UUID = demoId("district:$name")
    }

    /** Same derivation as `DevAdminSeeder.demoId`, so the dev admin logins (Hyderabad, Warangal coordinators) see the seeded data. */
    fun demoId(key: String): UUID = UUID.nameUUIDFromBytes("bocw-demo/$key".toByteArray())

    val STATE_ID: UUID = demoId("state:Telangana")

    /** Weights are the share of workers; the two last districts are deliberately tiny so analytics suppression (<10) is visible. */
    val DISTRICTS = listOf(
        District("Hyderabad", 22.0, 17.3850, 78.4867),
        District("Rangareddy", 16.0, 17.2543, 78.2814),
        District("Medchal-Malkajgiri", 12.0, 17.5400, 78.5700),
        District("Sangareddy", 6.0, 17.6200, 78.0900),
        District("Warangal", 7.0, 17.9689, 79.5941),
        District("Hanamkonda", 5.0, 18.0000, 79.5600),
        District("Karimnagar", 6.0, 18.4392, 79.1288),
        District("Nizamabad", 5.0, 18.6725, 78.0941),
        District("Khammam", 5.0, 17.2473, 80.1514),
        District("Nalgonda", 5.0, 17.0575, 79.2690),
        District("Mahabubnagar", 5.0, 16.7488, 77.9855),
        District("Adilabad", 0.8, 19.6641, 78.5320, tribalShare = 0.40),
        District("Mulugu", 0.4, 18.1900, 80.0000, tribalShare = 0.45),
    )

    val ORIGIN_STATES = listOf(
        "Bihar" to listOf("Gaya", "Araria", "Madhubani"), "Uttar Pradesh" to listOf("Azamgarh", "Gorakhpur", "Basti"),
        "Odisha" to listOf("Ganjam", "Balangir", "Kalahandi"), "Jharkhand" to listOf("Dumka", "Giridih", "Pakur"),
        "West Bengal" to listOf("Murshidabad", "Malda", "Purulia"), "Chhattisgarh" to listOf("Bastar", "Surguja", "Raigarh"),
        "Andhra Pradesh" to listOf("Srikakulam", "Vizianagaram", "Anantapur"), "Karnataka" to listOf("Raichur", "Yadgir", "Kalaburagi"),
        "Maharashtra" to listOf("Nanded", "Latur", "Beed"),
    )

    val TELUGU_MALE = listOf(
        "Ravi", "Srinivas", "Venkatesh", "Narasimha", "Ramesh", "Suresh", "Mahesh", "Naresh", "Rajesh", "Anil", "Sai Kumar", "Krishna", "Ganesh",
        "Prasad", "Nagaraju", "Yadagiri", "Mallesh", "Balaraju", "Shankar", "Bhaskar", "Kiran", "Vijay", "Raju", "Chandra Shekar", "Lingaiah",
        "Sammaiah", "Venkanna", "Somaiah", "Ravinder", "Mohan",
    )
    val HINDI_MALE = listOf(
        "Sunil", "Dinesh", "Mukesh", "Pappu", "Santosh", "Manoj", "Sanjay", "Vinod", "Ajay", "Rakesh", "Birendra", "Pradeep", "Dharmendra", "Ramesh",
        "Suresh", "Kailash", "Bablu", "Raju", "Arjun", "Hari Om", "Lalan", "Shivnath", "Ramchandra", "Jitendra",
    )
    val TELUGU_FEMALE = listOf(
        "Lakshmi", "Padma", "Saritha", "Anitha", "Sunitha", "Swapna", "Jyothi", "Rajeshwari", "Mamatha", "Vijaya", "Bharathi", "Kavitha", "Sujatha",
        "Yadamma", "Narsamma", "Pochamma", "Laxmamma", "Sarojini", "Radhika", "Shobha",
    )
    val HINDI_FEMALE = listOf(
        "Sita", "Geeta", "Radha", "Sunita", "Meena", "Kamla", "Savitri", "Rekha", "Pooja", "Laxmi", "Sushila", "Parvati", "Munni", "Basanti", "Rani",
    )
    /** Neutral suffixes only (nothing that implies a caste), so the synthetic names cannot suggest a social category. */
    val MALE_SUFFIX = listOf("Kumar", "Rao", "Prasad", "Babu", "Raju", "Das", "Lal", "Singh", "Yadav")
    val FEMALE_SUFFIX = listOf("Devi", "Kumari", "Bai", "Rani", "Amma")

    val VILLAGES = listOf(
        "Shamshabad", "Ibrahimpatnam", "Keesara", "Medchal", "Shankarpally", "Patancheru", "Hayathnagar", "Uppal", "Kukatpally", "Gachibowli",
        "Narsingi", "Moinabad", "Chevella", "Jinnaram", "Ghatkesar", "Bachupally", "Manikonda", "Kothur", "Maheshwaram", "Pargi",
    )
    val EMPLOYERS = listOf(
        "Sri Sai Constructions", "Lakshmi Infra Projects", "Venkateswara Builders", "Deccan Civil Works", "Godavari Developers",
        "Charminar Contractors", "Krishna Realty", "Nizam Infrastructure", "Bhagyanagar Housing", "Telangana Roadworks (synthetic)",
    )
    val BANKS = listOf(
        Triple("State Bank of India", "SBIN", "Main Branch"), Triple("Andhra Pradesh Grameena Vikas Bank", "APGV", "Local Branch"),
        Triple("Telangana Grameena Bank", "SBIN", "Rural Branch"), Triple("Canara Bank", "CNRB", "Town Branch"),
        Triple("Union Bank of India", "UBIN", "Market Branch"), Triple("India Post Payments Bank", "IPOS", "Post Office"),
    )

    val SOCIAL_CATEGORIES = listOf("SC" to 0.18, "ST" to 0.08, "BC" to 0.45, "MINORITIES" to 0.06, "OTHERS" to 0.23)
    val TRADES = listOf(
        "construction_labourer" to 0.38, "mason" to 0.20, "centring_worker" to 0.10, "carpenter" to 0.07, "painter" to 0.07,
        "electrician" to 0.05, "plumber" to 0.04, "other" to 0.09,
    )

    fun <T> weighted(rng: SplittableRandom, items: List<Pair<T, Double>>): T {
        var r = rng.nextDouble() * items.sumOf { it.second }
        for ((v, w) in items) {
            r -= w
            if (r < 0) return v
        }
        return items.last().first
    }

    fun personName(rng: SplittableRandom, female: Boolean, telugu: Boolean): String {
        val pool = if (female) (if (telugu) TELUGU_FEMALE else HINDI_FEMALE) else (if (telugu) TELUGU_MALE else HINDI_MALE)
        val suffix = if (female) FEMALE_SUFFIX else MALE_SUFFIX
        return pool[rng.nextInt(pool.size)] + " " + suffix[rng.nextInt(suffix.size)]
    }
}
