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
    runtimeOnly("org.postgresql:postgresql")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation(libs.springdoc.webmvc.ui)
    implementation(libs.logstash.logback.encoder)
    implementation(libs.aws.sdk.s3)
    implementation(libs.jsqlparser) // analytics: AST validation of /v1/admin/ask SQL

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
