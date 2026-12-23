package org.bocw.platform.records

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.system.exitProcess
import org.bocw.platform.PlatformApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.beans.factory.getBean

/**
 * Loads the NGO's workbook on the server itself (`ankita import FILE --privacy-approved-by NAME`), or the made-up one (`--sample`).
 * Starts the application without taking requests or jobs, so the same keys, rules and audit log apply. Prints counts only.
 */
fun main(argv: Array<String>) {
    val options = argv.filter { it.startsWith("--") }.associate { it.removePrefix("--").substringBefore('=') to it.substringAfter('=', "") }
    val file = argv.firstOrNull { !it.startsWith("--") }?.let(::File)
    val sample = "sample" in options
    if (sample == (file != null)) stop("usage: FILE.xlsx --privacy-approved-by=NAME [--out=FOLDER], or --sample")
    if (file != null && !file.isFile) stop("no such file")
    val code = try {
        SpringApplicationBuilder(PlatformApplication::class.java).web(WebApplicationType.SERVLET).run(
            "--server.port=0", "--server.address=127.0.0.1", "--bocw.jobs.runner-enabled=false", "--spring.main.banner-mode=off", "--logging.level.root=WARN",
        ).use { ctx ->
            val importer = ctx.getBean<RecordsImporter>()
            val report = if (sample) importer.importSample(SampleSheet.tabs(LocalDate.now()))
            else {
                ctx.getBean<ImportGuard>().real(options["privacy-approved-by"])      // before the file is even opened
                importer.importReal(Xlsx.read(file!!, CampSheet.SHARED_COLUMNS), options["privacy-approved-by"])
            }
            println(report.text())
            options["out"]?.takeIf { it.isNotEmpty() }?.let { folder ->
                val name = "import-check-" + DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now()) + ".csv"
                File(folder, name).writeText(report.csv())
                println("The list of lines to check: $name")
            }
        }
        0
    } catch (e: Exception) {
        val refused = generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is ImportRefused }
        // a database or parser message could quote a cell: only the kind of error is printed
        System.err.println(refused?.message ?: "The import stopped (${generateSequence<Throwable>(e) { it.cause }.last().javaClass.simpleName}). Run it again: what is loaded already is left alone.")
        1
    }
    exitProcess(code)
}

private fun stop(message: String): Nothing { System.err.println(message); exitProcess(2) }
