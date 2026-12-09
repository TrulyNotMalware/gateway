import org.gradle.kotlin.dsl.withType
import org.jlleitschuh.gradle.ktlint.tasks.GenerateReportsTask
import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.spring") version "2.4.21"
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
}

group = "dev.notypie"
version = "alpha"

// Versions the Spring Boot BOM does not manage. Declared as extra["…"] = "…" (a form Dependabot's
// Gradle parser reads) and read back below; `val x by extra("…")` is deprecated since Gradle 9.6.
// Spring Boot itself follows the plugin version (SpringBootPlugin.BOM_COORDINATES), and
// kotlinx-coroutines follows the Boot BOM: io.spring.dependency-management overrode the separate
// coroutines BOM anyway (on Boot 4.1: 1.11.0 -> 1.10.2; Boot 4.2 manages 1.11.0 itself).
extra["springCloudVersion"] = "2026.0.0"
extra["kotestVersion"] = "6.2.7"
extra["mockkVersion"] = "1.14.13"
extra["redissonVersion"] = "4.8.0"
extra["reactorKotlinExtensionVersion"] = "1.3.3"
extra["kotlinLoggingVersion"] = "8.0.7"

val springCloudVersion = extra["springCloudVersion"] as String
val kotestVersion = extra["kotestVersion"] as String
val mockkVersion = extra["mockkVersion"] as String
val redissonVersion = extra["redissonVersion"] as String
val reactorKotlinExtensionVersion = extra["reactorKotlinExtensionVersion"] as String
val kotlinLoggingVersion = extra["kotlinLoggingVersion"] as String

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
        vendor = JvmVendorSpec.ADOPTIUM
    }
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        freeCompilerArgs.addAll(
            "-Xjsr305=strict",
            // -Xannotation-default-target=param-property dropped: it is the default in Kotlin 2.4+
            // and the compiler now flags it as redundant.
            "-java-parameters",
            "-jvm-default=no-compatibility",
        )
    }
}

dependencies {
    // Kotest-bom
    implementation(platform("io.kotest:kotest-bom:$kotestVersion"))
    // Spring-cloud-bom
    implementation(
        platform("org.springframework.cloud:spring-cloud-dependencies:$springCloudVersion"),
    )
    // Springboot-bom
    implementation(platform(SpringBootPlugin.BOM_COORDINATES))
    // Redisson client
    implementation("org.redisson:redisson-spring-boot-starter:$redissonVersion")

    // Coroutine
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    // Reactor Kotlin extensions
    implementation("io.projectreactor.kotlin:reactor-kotlin-extensions:$reactorKotlinExtensionVersion")
    // actuator
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Kotlin logging
    implementation("io.github.oshai:kotlin-logging-jvm:$kotlinLoggingVersion")

    implementation(kotlin("reflect"))
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("org.springframework.cloud:spring-cloud-starter-gateway-server-webflux")
    implementation("org.springframework.cloud:spring-cloud-starter-circuitbreaker-reactor-resilience4j")

    implementation("org.springframework.boot:spring-boot-starter-cache")
    implementation("com.github.ben-manes.caffeine:caffeine")

    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")

    implementation("io.micrometer:micrometer-registry-prometheus")

    testImplementation("org.springframework.boot:spring-boot-starter-test") {
        exclude(group = "org.junit.vintage", module = "junit-vintage-engine")
    }
    testImplementation("io.projectreactor:reactor-test")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")

    testImplementation("io.mockk:mockk:$mockkVersion")
    testImplementation("io.kotest:kotest-runner-junit5")
    testImplementation("io.kotest:kotest-extensions-spring")
    testImplementation("io.kotest:kotest-assertions-core")
}

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs(
        "-Xmx4g",
        "-Dfile.encoding=UTF-8",
        "-XX:+EnableDynamicAgentLoading",
        "--add-opens",
        "java.base/java.lang=ALL-UNNAMED",
        "--add-opens",
        "java.base/java.util=ALL-UNNAMED",
    )
}

// ktlint has to run on the Kotlin compiler its own release was built against. The Boot BOM's
// kotlin.version follows the Kotlin plugin, and io.spring.dependency-management applies it to
// every configuration — including the ones the ktlint plugin resolves its engine from. From Kotlin
// 2.4.20 on that breaks every ktlint task ("KtLint failed to parse file", caused by "Extensions
// storage is not registered"; JLLeitschuh/ktlint-gradle#1116). Hand those configurations back the
// Kotlin versions ktlint's own POMs ask for.
configurations.matching { it.name.startsWith("ktlint") }.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin") {
            requested.version?.let { useVersion(it) }
        }
    }
}

tasks.withType<GenerateReportsTask> {
    reportsOutputDirectory.set(
        rootProject.layout.buildDirectory.dir(
            "reports/ktlint/${project.name}",
        ),
    )
}
