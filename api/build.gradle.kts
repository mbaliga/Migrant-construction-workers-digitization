import org.springframework.boot.gradle.tasks.bundling.BootJar

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-Xjsr305=strict")
    }
}

dependencyManagement {
    imports {
        mavenBom(libs.aws.sdk.bom.get().toString())
    }
}

dependencies {
    implementation(project(":shared-model"))

    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-data-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-aop")
    implementation("org.springframework.security:spring-security-oauth2-jose") // Nimbus JWT (HS256/ES256)
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.postgresql:postgresql") // runtime driver; the seed tool also uses its COPY API
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation(libs.springdoc.webmvc.ui)
    implementation(libs.logstash.logback.encoder)
    implementation(libs.aws.sdk.s3)
    implementation(libs.jsqlparser) // analytics: AST validation of /v1/admin/ask SQL
    implementation(libs.rdf4j.rio.turtle) // ontology: parses docs/ontology/bocw.ttl (OWL 2 + SKOS)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.postgresql:postgresql")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    testImplementation("org.testcontainers:minio")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The api reads the OCR form template (script hints per field) from the same file the ml-worker uses: single source of truth.
tasks.processResources {
    from(rootProject.layout.projectDirectory.dir("ml-worker/templates")) { into("capture/templates") }
    // ... and the ontology from docs/ontology (OntologyLoader reads ontology/bocw.ttl)
    from(rootProject.layout.projectDirectory.dir("docs/ontology")) { into("ontology"); include("*.ttl") }
}

// The seed and fixtures tools have their own main() in this module, so name the application class explicitly.
springBoot {
    mainClass.set("org.bocw.platform.PlatformApplicationKt")
}

tasks.withType<BootJar> {
    archiveFileName.set("bocw-api.jar")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// One-command OpenAPI export: ./gradlew :api:exportOpenApi  -> docs/openapi.yaml
tasks.register<Test>("exportOpenApi") {
    group = "documentation"
    description = "Boots the API against Testcontainers Postgres and writes docs/openapi.yaml"
    val sourceSet = sourceSets["test"]
    testClassesDirs = sourceSet.output.classesDirs
    classpath = sourceSet.runtimeClasspath
    useJUnitPlatform()
    filter { includeTestsMatching("org.bocw.platform.common.OpenApiExportTest") }
    systemProperty("openapi.export.path", rootProject.layout.projectDirectory.file("docs/openapi.yaml").asFile.absolutePath)
    outputs.upToDateWhen { false }
}

// Synthetic data generator:  ./gradlew :api:seed --args='--workers=10000'   (see README "Seed data")
tasks.register<JavaExec>("seed") {
    group = "application"
    description = "Generates fake workers, families, enrollments, eligibility, shifts, bundles and claims (default 10,000 workers)"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("org.bocw.platform.seed.SeedMainKt")
    jvmArgs("-Xmx3g")
    workingDir = rootProject.projectDir
}

// Load-test fixtures (JWTs and pre-signed bundle bodies):  ./gradlew :api:loadFixtures   (see loadtest/README.md)
tasks.register<JavaExec>("loadFixtures") {
    group = "application"
    description = "Writes loadtest/data/*.json: worker + tech JWTs and pre-signed POST /v1/bundles bodies for the seeded dataset"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("org.bocw.platform.seed.FixturesMainKt")
    jvmArgs("-Xmx1g")
    workingDir = rootProject.projectDir
}
