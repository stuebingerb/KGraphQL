import kotlinx.benchmark.gradle.JvmBenchmarkTarget

plugins {
    id("library-conventions")
    id("java-test-fixtures")
    alias(libs.plugins.kotlinx.benchmark)
    alias(libs.plugins.kotlinx.kover)
}

lateinit var benchmarkImplementation: String

sourceSets {
    benchmarkImplementation = create("jvm").implementationConfigurationName
}

kotlin
    .target
    .compilations
    .getByName("jvm")
    .associateWith(kotlin.target.compilations.getByName("main"))

benchmark {
    targets {
        register("jvm") {
            this as JvmBenchmarkTarget
            jmhVersion = "1.37"
        }
    }
}

dependencies {
    // api: BatchLoader, ExecutionResult and the loader factory are part of the data loader API
    api(libs.kdataloader)
    implementation(kotlin("reflect"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jackson.core.databind)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.aedile)

    testImplementation(libs.kotest)
    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.junit.jupiter.params)
    testImplementation(libs.kotlinx.coroutines.debug)
    testImplementation(libs.kotlinx.coroutines.test)

    testFixturesImplementation(libs.kotest)
    testFixturesImplementation(libs.kotest.json)

    benchmarkImplementation(libs.kotlinx.benchmark.runtime)
}
