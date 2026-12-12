plugins {
    java
    application
}

group = "com.vknair"
version = "1.0.0"

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

dependencies {
    implementation("com.fasterxml.jackson.core:jackson-databind:2.21.9")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("io.prometheus:prometheus-metrics-core:1.10.0")
    implementation("io.prometheus:prometheus-metrics-exporter-httpserver:1.10.0")
    implementation("io.prometheus:prometheus-metrics-instrumentation-jvm:1.10.0")
    implementation("org.slf4j:slf4j-simple:2.0.20")
    runtimeOnly("org.postgresql:postgresql:42.7.15")
    // H2 in PostgreSQL mode for running without a database server, and for unit tests.
    runtimeOnly("com.h2database:h2:2.5.252")

    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testImplementation("org.junit.jupiter:junit-jupiter-params:6.1.3")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "com.vknair.ledger.LedgerServer"
    // Size the heap from the container memory limit instead of the host's memory.
    applicationDefaultJvmArgs = listOf("-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError")
}

tasks.jar {
    manifest {
        attributes("Implementation-Version" to project.version)
    }
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
