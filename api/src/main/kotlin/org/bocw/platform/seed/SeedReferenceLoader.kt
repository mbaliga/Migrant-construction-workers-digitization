package org.bocw.platform.seed

import java.sql.Connection
import java.time.LocalDate
import java.util.UUID
import java.util.stream.IntStream
import org.bocw.platform.seed.SeedReference.DISTRICTS

/** Loads the small, non-bulk tables: regions, sites with geofences, admins, field techs with real EC device keys, a month of signed shifts and daily metrics. */
class SeedReferenceLoader(private val db: DbConfig, private val seed: Long, private val asOf: LocalDate, private val workers: Int, private val techCount: Int) {

    fun load(c: Connection): World {
        regions(c)
        val sites = sites(c)
        admins(c)
        val techs = techs(c)
        val byDistrict = techs.groupBy { it.district.name }
        val world = World(seed, asOf, techs, byDistrict, sites.groupBy { it.district.name })
        shiftsAndMetrics(c, world)
        return world
    }

    private fun regions(c: Connection) {
        c.prepareStatement("INSERT INTO region (id, state, district, parent_id) VALUES (?, ?, ?, ?) ON CONFLICT (id) DO NOTHING").use { ps ->
            fun add(id: UUID, state: String, district: String?, parent: UUID?) {
                ps.setObject(1, id); ps.setString(2, state); ps.setString(3, district); ps.setObject(4, parent); ps.addBatch()
            }
            add(SeedReference.STATE_ID, "Telangana", null, null)
            DISTRICTS.forEach { add(it.regionId, "Telangana", it.name, SeedReference.STATE_ID) }
            SeedReference.ORIGIN_STATES.forEach { (state, _) -> add(SeedReference.demoId("state:$state"), state, null, null) }
            ps.executeBatch()
        }
    }

    private fun sites(c: Connection): List<Site> {
        val perDistrict = (5 + workers / 20_000).coerceIn(5, 60)
        val out = ArrayList<Site>()
        val rows = CopyRows("site", listOf("id", "region_id", "name", "site_type", "geofence", "created_at", "updated_at"))
        val types = listOf("construction site", "labour camp", "naka")
        DISTRICTS.forEachIndexed { di, d ->
            for (k in 0 until perDistrict) {
                val rng = rngFor(seed, 5_000_000L + di, k.toLong())
                val lat = d.lat + (rng.nextDouble() - 0.5) * 0.12
                val lng = d.lng + (rng.nextDouble() - 0.5) * 0.12
                val id = uuid7(seed, asOf.minusYears(2).atIst(9).toEpochMilli(), 5_100_000L + di, k.toLong())
                out += Site(id, d, lat, lng)
                val h = 0.0012  // ~130 m half-width: a small yard-sized geofence
                val poly = "SRID=4326;POLYGON((${lng - h} ${lat - h}, ${lng + h} ${lat - h}, ${lng + h} ${lat + h}, ${lng - h} ${lat + h}, ${lng - h} ${lat - h}))"
                rows.row(id, d.regionId, "${d.name} site ${k + 1} (synthetic)", types[rng.nextInt(types.size)], poly, asOf.minusYears(2).atIst(9), asOf.minusYears(2).atIst(9))
            }
        }
        rows.flush(c)
        return out
    }

    private fun admins(c: Connection) {
        val byEmail = mapOf("hyd@demo.bocw.example" to "Hyderabad", "wgl@demo.bocw.example" to "Warangal")
        c.prepareStatement("INSERT INTO admin_user (id, email, display_name, role, region_ids) VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING").use { ps ->
            for ((email, _, role) in DEV_ADMINS) {
                val regions: Array<UUID> = when (role) {
                    "super_admin" -> emptyArray()
                    "state_admin" -> arrayOf(SeedReference.STATE_ID)
                    else -> arrayOf(SeedReference.demoId("district:${byEmail.getValue(email)}"))
                }
                ps.setObject(1, SeedReference.demoId("admin:$email")); ps.setString(2, email); ps.setString(3, "Demo $role")
                ps.setString(4, role); ps.setArray(5, c.createArrayOf("uuid", regions)); ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    /** Techs per district proportional to worker share (largest remainder, at least one per district when there are enough techs). */
    private fun techDistricts(): List<SeedReference.District> {
        val total = DISTRICTS.sumOf { it.weight }
        val exact = DISTRICTS.map { techCount * it.weight / total }
        val counts = exact.map { it.toInt() }.toIntArray()
        var left = techCount - counts.sum()
        exact.indices.sortedByDescending { exact[it] - counts[it] }.forEach { if (left > 0) { counts[it]++; left-- } }
        if (techCount >= DISTRICTS.size) {
            for (i in counts.indices) if (counts[i] == 0) {
                val donor = counts.indices.maxByOrNull { counts[it] }!!
                counts[donor]--; counts[i]++
            }
        }
        return DISTRICTS.indices.flatMap { i -> List(counts[i]) { DISTRICTS[i] } }
    }

    private fun techs(c: Connection): List<Tech> {
        val dist = techDistricts()
        val keys = IntStream.range(0, dist.size).parallel().mapToObj { DeviceKeyPair.derive(seed, it) }.toList()
        val techs = dist.mapIndexed { i, d ->
            val rng = rngFor(seed, 6_000_000L + i)
            val id = uuid7(seed, asOf.minusYears(1).atIst(9).toEpochMilli(), 6_100_000L, i.toLong())
            val devId = uuid7(seed, asOf.minusYears(1).atIst(9, 5).toEpochMilli(), 6_200_000L, i.toLong())
            Tech(i, id, "TS-FT-%04d".format(i + 1), d, devId, keys[i], "60%08d".format(90_000_000 + i), SeedReference.personName(rng, rng.nextDouble() < 0.3, true))
        }
        val tech = CopyRows(
            "field_tech", listOf(
                "id", "employee_code", "full_name", "role", "home_district", "assigned_region_id", "languages", "joined_on", "employment_type", "blood_group", "status", "created_at", "updated_at",
            ),
        )
        val bloods = listOf("O+", "A+", "B+", "AB+", "O-")
        val device = CopyRows("device", listOf("id", "tech_id", "model", "android_version", "public_key", "key_algorithm", "enrolled_at", "last_seen_at", "created_at", "updated_at"))
        for (t in techs) {
            val rng = rngFor(seed, 6_300_000L + t.index)
            val joined = asOf.minusDays(rng.nextInt(60, 700).toLong())
            tech.row(
                t.id, t.code, t.name, if (t.index % 25 == 24) "supervisor" else "field_tech", t.district.name, t.district.regionId, listOf("te", "hi", "en"), joined,
                listOf("staff", "contract", "volunteer")[rng.nextInt(3)], bloods[rng.nextInt(bloods.size)], if (rng.nextDouble() < 0.02) "on_leave" else "active",
                joined.atIst(9), joined.atIst(9),
            )
            device.row(t.deviceId, t.id, "Synthetic Android handset", "13", t.key.publicDer, "ECDSA_P256", joined.atIst(10), asOf.minusDays(1).atIst(18), joined.atIst(10), joined.atIst(10))
        }
        tech.flush(c); device.flush(c)
        return techs
    }

    /** Thirty days of check-in/out per tech: real ECDSA signatures over canonical JSON, flagged events, plus tech_daily_metrics. */
    private fun shiftsAndMetrics(c: Connection, w: World) {
        val shift = CopyRows(
            "shift", listOf(
                "id", "tech_id", "site_id", "region_id", "device_id", "check_in_at", "check_in_device_at", "check_in_lat", "check_in_lng", "check_in_accuracy_m", "check_in_payload", "check_in_sig",
                "check_out_at", "check_out_device_at", "check_out_lat", "check_out_lng", "check_out_accuracy_m", "check_out_payload", "check_out_sig", "in_geofence", "out_geofence",
                "integrity_flags", "created_at", "updated_at", "created_by",
            ),
        )
        val ev = CopyRows(
            "shift_event", listOf("id", "shift_id", "tech_id", "device_id", "region_id", "site_id", "kind", "nonce", "device_at", "received_at", "lat", "lng", "accuracy_m", "in_geofence", "integrity_flags", "payload_sha256"),
        )
        val metrics = CopyRows(
            "tech_daily_metrics", listOf("tech_id", "day", "hours_on_site", "enrollments", "median_capture_min", "fields_corrected_pct", "bundles_rejected", "claims_followed_up", "km_travelled", "region_id"),
        )
        for (t in w.techs) {
            val sites = w.sitesByDistrict.getValue(t.district.name)
            for (off in 1..30) {
                val day = asOf.minusDays(off.toLong())
                val rng = rngFor(seed, 9_000_000L + t.index, day.toEpochDay())
                if (!w.shiftWorks(t.index, day)) continue
                val site = sites[(t.index + day.dayOfMonth) % sites.size]
                val shiftId = w.shiftId(t.index, day)
                val inAt = day.atIst(8, 30).plusSeconds((rng.nextInt(-25, 26) * 60).toLong())
                val outAt = day.atIst(17, 30).plusSeconds((rng.nextInt(-40, 41) * 60).toLong())
                val flags = ArrayList<String>()
                val skew = rng.nextDouble() < 0.03
                if (skew) flags += "clock_skew"
                if (rng.nextDouble() < 0.01) flags += "mock_location"
                if (rng.nextDouble() < 0.01) flags += "impossible_travel"
                val inside = rng.nextDouble() < 0.95
                if (!inside) flags += "out_of_geofence"
                val jitter = if (inside) 0.0004 else 0.004
                val inLat = site.lat + (rng.nextDouble() - 0.5) * jitter; val inLng = site.lng + (rng.nextDouble() - 0.5) * jitter
                val outLat = site.lat + (rng.nextDouble() - 0.5) * 0.0004; val outLng = site.lng + (rng.nextDouble() - 0.5) * 0.0004
                val inDevice = if (skew) inAt.plusSeconds(7 * 60) else inAt
                val acc = 5.0 + rng.nextInt(0, 20)
                val mock = "mock_location" in flags
                val nIn = "%016x".format(rng.nextLong()); val nOut = "%016x".format(rng.nextLong())
                val ein = Signed.shiftEvent(t.key, t.id, t.deviceId, site.id, inLat, inLng, acc, inDevice, nIn, "check_in", mock)
                val eout = Signed.shiftEvent(t.key, t.id, t.deviceId, site.id, outLat, outLng, acc, outAt, nOut, "check_out")
                val f = flags.toList()
                shift.row(
                    shiftId, t.id, site.id, t.district.regionId, t.deviceId, inAt, inDevice, inLat, inLng, acc, ein.canonical, ein.signature, outAt, outAt, outLat, outLng, acc, eout.canonical,
                    eout.signature, inside, true, f, inAt, outAt, t.id,
                )
                ev.row(uuid7(seed, inAt.toEpochMilli(), 9_100_000L + t.index, day.toEpochDay()), shiftId, t.id, t.deviceId, t.district.regionId, site.id, "check_in", nIn, inDevice, inAt, inLat, inLng, acc, inside, f, ein.sha256)
                ev.row(uuid7(seed, outAt.toEpochMilli(), 9_200_000L + t.index, day.toEpochDay()), shiftId, t.id, t.deviceId, t.district.regionId, site.id, "check_out", nOut, outAt, outAt, outLat, outLng, acc, true, emptyList<String>(), eout.sha256)
                metrics.row(
                    t.id, day, 7.5 + rng.nextDouble() * 2, rng.nextInt(0, 13), 4.0 + rng.nextDouble() * 4, rng.nextDouble() * 20, rng.nextInt(0, 3), rng.nextInt(0, 6),
                    5.0 + rng.nextDouble() * 35, t.district.regionId,
                )
            }
            if (shift.rows > 20_000) { shift.flush(c); ev.flush(c); metrics.flush(c) }
        }
        shift.flush(c); ev.flush(c); metrics.flush(c)
    }
}
