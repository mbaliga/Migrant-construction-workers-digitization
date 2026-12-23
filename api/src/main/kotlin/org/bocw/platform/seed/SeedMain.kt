package org.bocw.platform.seed

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.LongAdder
import kotlin.system.exitProcess
import org.bocw.platform.eligibility.RuleFacts
import org.bocw.platform.eligibility.SchemeFacts
import org.bocw.platform.seed.SeedReference.DISTRICTS
import org.flywaydb.core.Flyway
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder

/** Parsed `--key=value` / `--key value` / `--flag` arguments. */
class Args(raw: Array<String>) {
    private val m = HashMap<String, String>()

    init {
        var i = 0
        while (i < raw.size) {
            val a = raw[i]
            require(a.startsWith("--")) { "unexpected argument '$a' (use --key=value)" }
            val body = a.removePrefix("--")
            if ('=' in body) m[body.substringBefore('=')] = body.substringAfter('=')
            else if (i + 1 < raw.size && !raw[i + 1].startsWith("--")) m[body] = raw[++i] else m[body] = "true"
            i++
        }
    }

    fun str(k: String, d: String? = null) = m[k] ?: d
    fun int(k: String, d: Int) = m[k]?.replace("_", "")?.toInt() ?: d
    fun long(k: String, d: Long) = m[k]?.toLong() ?: d
    fun flag(k: String) = m[k]?.let { it == "true" } ?: false
}

class DbConfig {
    val url: String = env("DB_URL", "jdbc:postgresql://localhost:5432/bocw")
    val ownerUser: String = env("DB_OWNER_USER", "bocw")
    val ownerPassword: String = env("DB_OWNER_PASSWORD", "bocw_dev")
    val appPassword: String = env("DB_APP_PASSWORD", "bocw_app_dev")
    val masterKey: ByteArray = Base64.getDecoder().decode(env2("BOCW_MASTER_KEY", "CRYPTO_MASTER_KEY", "ZGV2LW9ubHktbWFzdGVyLWtleS0zMi1ieXRlcy0hISE="))
    val blindKey: ByteArray = Base64.getDecoder().decode(env2("BOCW_BLIND_INDEX_KEY", "CRYPTO_BLIND_INDEX_KEY", "ZGV2LW9ubHktYmxpbmQtaW5kZXgta2V5LTMyLWJ5dGVz"))

    /** A connection as the schema owner, acting as the internal `system` role so row-level security lets the bulk load through. */
    fun connect(): Connection = DriverManager.getConnection(url, ownerUser, ownerPassword).also { c ->
        c.createStatement().use { it.execute("SELECT set_config('app.role', 'system', false)") }
    }

    fun migrate() {
        Flyway.configure().dataSource(url, ownerUser, ownerPassword).locations("classpath:db/migration")
            .placeholders(mapOf("app_db_password" to appPassword)).load().migrate()
    }

    private fun env(k: String, d: String) = System.getenv(k)?.takeIf { it.isNotBlank() } ?: d
    private fun env2(a: String, b: String, d: String) = System.getenv(a)?.takeIf { it.isNotBlank() } ?: env(b, d)
}

private val SEED_TRIGGERS = listOf(
    "worker" to "worker_activation_consent", "worker" to "worker_change_log", "dependant" to "dependant_change_log", "nominee" to "nominee_change_log",
    "enrollment" to "enrollment_change_log", "consent" to "consent_change_log", "claim" to "claim_change_log",
)

/** Preserved tables: reference data and the append-only audit log. Everything else is truncated by --reset. */
private val KEEP_TABLES = setOf("flyway_schema_history", "scheme", "scheme_rule", "spatial_ref_sys")

fun main(argv: Array<String>) {
    val a = Args(argv)
    if (a.flag("help")) {
        println(
            """
            Synthetic data generator for the BOCW platform (all data is fake).
              ./gradlew :api:seed --args='--workers=10000'
            Options: --workers=N (default 10000) --seed=N (42) --threads=N (cores) --chunk=N (1000) --as-of=YYYY-MM-DD (today)
                     --techs=N (default min(2000, workers/200, at least 10)) --reset (truncate existing data first) --out=DIR (seed-output)
            DB from env: DB_URL DB_OWNER_USER DB_OWNER_PASSWORD DB_APP_PASSWORD, keys CRYPTO_MASTER_KEY CRYPTO_BLIND_INDEX_KEY (must match the API).
            """.trimIndent(),
        )
        return
    }
    val workers = a.int("workers", 10_000)
    val seed = a.long("seed", 42)
    val threads = a.int("threads", Runtime.getRuntime().availableProcessors())
    val chunk = a.int("chunk", 1_000)
    val asOf = a.str("as-of")?.let(LocalDate::parse) ?: LocalDate.now(IST)
    val techCount = a.int("techs", (workers / 200).coerceIn(10, 2000))
    val out = Path.of(a.str("out", "seed-output")!!)
    val db = DbConfig()
    val t0 = System.nanoTime()
    fun secs() = (System.nanoTime() - t0) / 1e9

    println("seed: workers=$workers seed=$seed asOf=$asOf threads=$threads techs=$techCount chunk=$chunk db=${db.url}")
    db.migrate()
    db.connect().use { c ->
        if (a.flag("reset")) reset(c)
        val existing = c.createStatement().use { s -> s.executeQuery("SELECT count(*) FROM worker").use { it.next(); it.getLong(1) } }
        if (existing > 0) {
            System.err.println("seed: the worker table already has $existing rows; re-run with --reset to wipe and reseed (never use against real data)")
            exitProcess(2)
        }
    }

    val workersLocation = db.connect()
    val world: World
    val catalog: SchemeCatalog
    workersLocation.use { c ->
        c.autoCommit = false
        catalog = loadCatalog(c)
        world = SeedReferenceLoader(db, seed, asOf, workers, techCount).load(c)
        c.commit()
    }
    println("seed: reference data loaded in %.1fs (techs=${world.techs.size}, sites=${world.sitesByDistrict.values.sumOf { it.size }})".format(secs()))

    val counters = Counters()
    val social = ConcurrentHashMap<SocialKey, LongAdder>()
    db.connect().use { c ->
        for ((table, trigger) in SEED_TRIGGERS) c.createStatement().use { it.execute("ALTER TABLE $table DISABLE TRIGGER $trigger") }
    }
    val chunkGen = WorkerChunk(world, catalog, db.masterKey, db.blindKey, counters, social)
    val next = AtomicInteger(0)
    val done = AtomicInteger(0)
    val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
    val pool: ExecutorService = Executors.newFixedThreadPool(threads)
    repeat(threads) {
        pool.submit {
            try {
                db.connect().use { c ->
                    c.autoCommit = false
                    c.createStatement().use { it.execute("SET synchronous_commit = off") }
                    while (failure.get() == null) {
                        val from = next.getAndAdd(chunk)
                        if (from >= workers) break
                        val to = minOf(workers, from + chunk)
                        chunkGen.run(c, from, to)
                        c.commit()
                        val d = done.addAndGet(to - from)
                        if (d / 10_000 != (d - (to - from)) / 10_000 || d == workers) {
                            println("seed: %,d / %,d workers  (%.0f workers/s, %.0fs)".format(d, workers, d / secs(), secs()))
                        }
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
    }
    pool.shutdown()
    pool.awaitTermination(24, TimeUnit.HOURS)
    failure.get()?.let { t ->
        System.err.println("seed: FAILED: ${t::class.simpleName}: ${t.message}")
        t.printStackTrace()
        exitProcess(1)
    }

    db.connect().use { c ->
        c.autoCommit = true
        println("seed: workers written in %.1fs; building change_log, analytics rollup, demo logins".format(secs()))
        finish(c, social, workers, db)
        for ((table, trigger) in SEED_TRIGGERS) c.createStatement().use { it.execute("ALTER TABLE $table ENABLE TRIGGER $trigger") }
        c.createStatement().use { it.execute("ANALYZE") }
        val problems = verify(c)
        val creds = writeCredentials(c, world, out, seed, db)
        printSummary(counters, world, workers, secs(), problems, creds, out)
        if (problems.isNotEmpty()) exitProcess(3)
    }
}

private fun reset(c: Connection) {
    val tables = ArrayList<String>()
    c.createStatement().use { s ->
        s.executeQuery(
            """SELECT schemaname || '.' || tablename FROM pg_tables
                WHERE schemaname IN ('public', 'analytics') AND tablename NOT LIKE 'audit_log%'""",
        ).use { rs -> while (rs.next()) tables += rs.getString(1) }
    }
    val victims = tables.filter { it.substringAfter('.') !in KEEP_TABLES }
    println("seed: --reset truncating ${victims.size} tables (reference schemes and the append-only audit_log are kept)")
    c.createStatement().use { it.execute("TRUNCATE ${victims.joinToString()} RESTART IDENTITY CASCADE") }
}

private fun loadCatalog(c: Connection): SchemeCatalog {
    val mapper = ObjectMapper()
    val schemes = ArrayList<SchemeFacts>()
    val amounts = HashMap<UUID, Int>()
    c.createStatement().use { s ->
        s.executeQuery("SELECT id, code, coalesce(amount_inr, 0) FROM scheme WHERE deleted_at IS NULL ORDER BY sort_order, code").use { rs ->
            while (rs.next()) {
                val id = rs.getObject(1, UUID::class.java)
                schemes += SchemeFacts(id, rs.getString(2)); amounts[id] = rs.getInt(3)
            }
        }
    }
    val rules = ArrayList<RuleFacts>()
    c.createStatement().use { s ->
        s.executeQuery(
            """SELECT r.id, r.scheme_id, r.waiting_days, r.min_age, r.max_age, r.applies_to, r.conditions::text, r.effective_from, r.effective_to
                 FROM scheme_rule r JOIN scheme s ON s.id = r.scheme_id WHERE r.deleted_at IS NULL AND s.deleted_at IS NULL ORDER BY r.effective_from, r.id""",
        ).use { rs ->
            while (rs.next()) {
                @Suppress("UNCHECKED_CAST")
                val cond = rs.getString(7)?.let { mapper.readValue(it, Map::class.java) as Map<String, Any?> }
                rules += RuleFacts(
                    rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getInt(3), rs.getInt(4).takeUnless { rs.wasNull() },
                    rs.getInt(5).takeUnless { rs.wasNull() }, rs.getString(6), cond, rs.getDate(8).toLocalDate(), rs.getDate(9)?.toLocalDate(),
                )
            }
        }
    }
    check(schemes.isNotEmpty()) { "no schemes found: migrations V40 seeds the PLACEHOLDER schemes" }
    return SchemeCatalog(schemes, rules, amounts)
}

/** Set-based work after the parallel load: change_log for sync, the social-category rollup, demo PINs. */
private fun finish(c: Connection, social: ConcurrentHashMap<SocialKey, LongAdder>, workers: Int, db: DbConfig) {
    val st = c.createStatement()
    st.execute("INSERT INTO change_log (entity, entity_id, region_id, op, version) SELECT 'worker', id, region_id, 'insert', 1 FROM worker")
    for (t in listOf("dependant", "nominee", "enrollment", "consent", "claim")) {
        st.execute("INSERT INTO change_log (entity, entity_id, region_id, op, version) SELECT '$t', x.id, w.region_id, 'insert', 1 FROM $t x JOIN worker w ON w.id = x.worker_id")
    }
    // --reset truncated change_log, which also held the rows migration V55 wrote for the reference tables: put them back so a tech's first sync gets schemes and rules
    for (t in listOf("scheme", "scheme_rule")) {
        st.execute("INSERT INTO change_log (entity, entity_id, region_id, op, version) SELECT '$t', x.id, NULL, 'insert', x.version FROM $t x WHERE NOT EXISTS (SELECT 1 FROM change_log l WHERE l.entity = '$t' AND l.entity_id = x.id)")
    }
    st.execute("ANALYZE change_log")
    // analytics.social_category_counts: exactly what the nightly rollup would compute (workers by district, registration month, category)
    val names = DISTRICTS.associate { it.regionId to it.name }
    c.prepareStatement(
        "INSERT INTO analytics.social_category_counts (region_id, district, month, category, workers, computed_at) VALUES (?, ?, ?, ?, ?, now())",
    ).use { ps ->
        for ((k, v) in social) {
            ps.setObject(1, k.region); ps.setString(2, names.getValue(k.region)); ps.setObject(3, java.sql.Date.valueOf(k.month))
            ps.setString(4, k.category); ps.setInt(5, v.sum().toInt()); ps.addBatch()
        }
        ps.executeBatch()
    }
    // demo PINs: bcrypt is deliberately slow, so only the demo workers get one (a worker sets their own PIN after an OTP login).
    val enc = BCryptPasswordEncoder(10)
    val blind = org.bocw.platform.crypto.BlindIndex(SeedKeyService(db.masterKey, db.blindKey))
    c.prepareStatement("INSERT INTO worker_pin (id, worker_id, pin_hash) VALUES (?, ?, ?)").use { ps ->
        for (i in 0 until minOf(WorkerChunk.DEMO_WORKERS, workers)) {
            ps.setObject(1, uuid7(0, Instant.now().toEpochMilli(), 900L, i.toLong()))
            ps.setObject(2, workerIdForIndex(c, blind, i))
            ps.setString(3, enc.encode(DEMO_PIN)); ps.addBatch()
        }
        ps.executeBatch()
    }
}

/** PIN of the 20 sample workers. A public beta server sets its own (SEED_DEMO_PIN): the default is published in this repository. */
val DEMO_PIN: String = System.getenv("SEED_DEMO_PIN")?.takeIf { it.matches(Regex("[0-9]{4}")) } ?: "4321"

/** Demo workers have phones 6000000000 + index; resolve ids by index through the blind index so we never need plaintext in SQL. */
private fun workerIdForIndex(c: Connection, blind: org.bocw.platform.crypto.BlindIndex, index: Int): UUID {
    c.prepareStatement("SELECT id FROM worker WHERE phone_bidx = ?").use { ps ->
        ps.setBytes(1, blind.phone("60%08d".format(index)))
        ps.executeQuery().use { rs -> check(rs.next()) { "demo worker $index missing" }; return rs.getObject(1, UUID::class.java) }
    }
}

private fun verify(c: Connection): List<String> {
    val problems = ArrayList<String>()
    fun one(sql: String): Long = c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getLong(1) } }
    val noConsent = one("SELECT count(*) FROM worker w WHERE w.status = 'active' AND NOT worker_has_required_consents(w.id)")
    if (noConsent != 0L) problems += "$noConsent active workers lack the required consents"
    val orphanElig = one("SELECT count(*) FROM worker w WHERE NOT EXISTS (SELECT 1 FROM eligibility e WHERE e.worker_id = w.id)")
    if (orphanElig != 0L) problems += "$orphanElig workers without eligibility rows"
    val badShare = one("SELECT count(*) FROM (SELECT worker_id FROM nominee GROUP BY worker_id HAVING sum(share_percent) <> 100) x")
    if (badShare != 0L) problems += "$badShare workers whose nominee shares do not sum to 100"
    return problems
}

class DemoCredentials(val json: String)

private fun writeCredentials(c: Connection, world: World, out: Path, seed: Long, db: DbConfig): DemoCredentials {
    Files.createDirectories(out)
    val m = ObjectMapper()
    val blind = org.bocw.platform.crypto.BlindIndex(SeedKeyService(db.masterKey, db.blindKey))
    val root = m.createObjectNode()
    root.put("note", "SYNTHETIC demo logins for local/dev stacks only. Never reuse in a real environment.")
    root.put("seed", seed)
    val ws = root.putArray("workers")
    for (i in 0 until WorkerChunk.DEMO_WORKERS) {
        val n = ws.addObject(); n.put("phone", "60%08d".format(i)); n.put("pin", DEMO_PIN); n.put("worker_id", workerIdForIndex(c, blind, i).toString())
    }
    val ts = root.putArray("techs")
    for (t in world.techs.take(10)) {
        val n = ts.addObject()
        n.put("employee_code", t.code); n.put("tech_id", t.id.toString()); n.put("device_id", t.deviceId.toString()); n.put("district", t.district.name)
        n.put("device_private_key_pkcs8_b64", t.key.privatePkcs8B64)
        n.put("site_id", world.sitesByDistrict.getValue(t.district.name).first().id.toString())
        n.put("site_lat", world.sitesByDistrict.getValue(t.district.name).first().lat); n.put("site_lng", world.sitesByDistrict.getValue(t.district.name).first().lng)
    }
    val admins = root.putArray("admins")
    for ((email, pw, role) in DEV_ADMINS) admins.addObject().put("email", email).put("password", pw).put("role", role)
    val file = out.resolve("demo-credentials.json")
    Files.writeString(file, m.writerWithDefaultPrettyPrinter().writeValueAsString(root))
    return DemoCredentials(file.toString())
}

/** What the credentials file and the summary show; the login itself reads application-dev.yml or application-beta.yml. */
private fun adminPassword(env: String, dev: String): String = System.getenv(env)?.takeIf { it.isNotBlank() } ?: dev

val DEV_ADMINS = listOf(
    Triple("super@demo.bocw.example", adminPassword("BETA_ADMIN_SUPER_PASSWORD", "dev-super-1234"), "super_admin"),
    Triple("state@demo.bocw.example", adminPassword("BETA_ADMIN_STATE_PASSWORD", "dev-state-1234"), "state_admin"),
    Triple("hyd@demo.bocw.example", adminPassword("BETA_ADMIN_HYD_PASSWORD", "dev-hyd-1234"), "district_coordinator"),
    Triple("wgl@demo.bocw.example", adminPassword("BETA_ADMIN_WGL_PASSWORD", "dev-wgl-1234"), "district_coordinator"),
)

private fun printSummary(counters: Counters, world: World, workers: Int, seconds: Double, problems: List<String>, creds: DemoCredentials, out: Path) {
    println()
    println("=== seed complete: %,d workers in %.1fs (%.0f workers/s) ===".format(workers, seconds, workers / seconds))
    counters.snapshot().filterKeys { !it.contains('.') || it.startsWith("worker.") || it.startsWith("claim.") }.forEach { (k, v) -> println("  %-32s %,d".format(k, v)) }
    println("  enrollments by status/term:")
    counters.snapshot().filterKeys { it.startsWith("enrollment.") }.forEach { (k, v) -> println("    %-30s %,d".format(k.removePrefix("enrollment."), v)) }
    println("  social category (counts per district/month are suppressed below 10 in analytics):")
    counters.snapshot().filterKeys { it.startsWith("social.") }.forEach { (k, v) -> println("    %-30s %,d".format(k.removePrefix("social."), v)) }
    println("  eligibility states:")
    counters.snapshot().filterKeys { it.startsWith("eligibility.") }.forEach { (k, v) -> println("    %-30s %,d".format(k.removePrefix("eligibility."), v)) }
    println("  nominees not spouse-first (expected warnings): ${counters.get("nominee.not_spouse_first")}")
    println()
    println("Demo logins (SYNTHETIC; dev stack only):")
    println("  worker : phone 6000000000 .. 6000000019, PIN $DEMO_PIN  (POST /v1/auth/worker/pin/login {\"phone\":\"6000000000\",\"pin\":\"$DEMO_PIN\"})")
    val t = world.techs.first()
    println("  tech   : employee_code ${t.code} (${t.district.name}); device key in ${creds.json} (POST /v1/auth/tech/challenge + /login, or scripts/smoke.sh)")
    DEV_ADMINS.forEach { (e, p, r) -> println("  admin  : %-26s %-18s %s (needs SPRING_PROFILES_ACTIVE=dev or beta)".format(e, p, r)) }
    println("  credentials file: ${creds.json}  (git-ignored)")
    if (problems.isNotEmpty()) {
        println("VERIFICATION PROBLEMS:"); problems.forEach { println("  - $it") }
    } else println("verification: ok (active workers have consents, every worker has eligibility rows, nominee shares sum to 100)")
}
