import org.gradle.api.tasks.testing.logging.TestExceptionFormat

// Java and test settings shared by all modules
plugins {
    `java-library`
}

val libs = the<VersionCatalogsExtension>().named("libs")

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

dependencies {
    api(enforcedPlatform(libs.findLibrary("jackson-bom").get()))
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-parameters")
}

testing {
    suites.withType<JvmTestSuite>().configureEach {
        useJUnitJupiter(libs.findVersion("junit").get().requiredVersion)
    }
}

tasks.withType<Test>().configureEach {
    // Some tests use files with Japanese names
    environment("LC_ALL", "C.UTF-8")
    testLogging {
        events("failed", "skipped")
        exceptionFormat = TestExceptionFormat.FULL
    }
}
