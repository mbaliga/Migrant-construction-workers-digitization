package org.bocw.platform.common

import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles

/**
 * Profiles that run on a public address. `prod` is the real service. `beta` is a public test server that holds SYNTHETIC data only
 * (docs/BETA_DEPLOY.md): it may use the mock SMS sender, the admin password login and one shared tester code, but, like `prod`, it
 * refuses to start with any secret that is published in this repository.
 */
object DeployProfiles {
    fun isPublic(env: Environment): Boolean = env.acceptsProfiles(Profiles.of("prod | beta"))

    /** Beta only: `beta` together with `prod` counts as prod, so a mistyped profile list never loosens production. */
    fun isBeta(env: Environment): Boolean = env.acceptsProfiles(Profiles.of("beta & !prod"))
}
