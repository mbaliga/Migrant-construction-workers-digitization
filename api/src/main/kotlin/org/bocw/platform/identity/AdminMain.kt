package org.bocw.platform.identity

import kotlin.system.exitProcess
import org.bocw.platform.PlatformApplication
import org.springframework.beans.factory.getBean
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.dao.DuplicateKeyException

/**
 * `ankita admin NAME MOBILE`, on the server itself: the first person with access, because everybody else is added on the web by an admin.
 * Starts the application without taking requests or jobs, so the same keys, rules and audit log apply.
 */
fun main(argv: Array<String>) {
    if (argv.size != 2 || argv[0].isBlank()) { System.err.println("usage: NAME MOBILE"); exitProcess(2) }
    val code = try {
        SpringApplicationBuilder(PlatformApplication::class.java).web(WebApplicationType.SERVLET).run(
            "--server.port=0", "--server.address=127.0.0.1", "--bocw.jobs.runner-enabled=false", "--spring.main.banner-mode=off", "--logging.level.root=WARN",
        ).use { ctx -> ctx.getBean<AccessAdminService>().addFirstAdmin(argv[0], argv[1]) }
        println("Added. The number can sign in as an admin."); 0
    } catch (e: DuplicateKeyException) {
        System.err.println("Somebody with this number has office access already."); 1
    } catch (e: IllegalArgumentException) {
        System.err.println("That is not an Indian mobile number."); 1
    }
    exitProcess(code)
}
