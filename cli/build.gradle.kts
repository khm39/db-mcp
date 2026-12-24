plugins {
    id("db-mcp.driver-tests-conventions")
    id("db-mcp.fat-jar-conventions")
    id("db-mcp.worker-jar-conventions")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":mcp"))
    implementation(project(":wire"))
    implementation(libs.jackson.databind)
    implementation(libs.maven.resolver.supplier)
    implementation(libs.picocli)
    runtimeOnly(libs.slf4j.nop)
}

// Include the jar of the driver process as it is
tasks.processResources {
    from(configurations.workerJarFile)
}

tasks.shadowJar {
    archiveBaseName = "db-mcp"
    manifest {
        attributes("Main-Class" to "com.kuraft.dbmcp.cli.Main")
    }
}

val applicationJar = JarsProperty("db-mcp.test.jar", files(tasks.shadowJar))

testing {
    suites {
        // Tests that run the finished jar from a terminal and an MCP client, as users do. They need Docker
        register<JvmTestSuite>("e2eTest") {
            dependencies {
                implementation(project())
                implementation(project(":core"))
                implementation(project(":wire"))
                implementation(testFixtures(project(":core")))
                implementation(libs.jackson.databind)
                implementation(libs.mcp)
                implementation(libs.pty4j)
            }
            targets.configureEach {
                testTask {
                    shouldRunAfter(tasks.test)
                    useJUnitPlatform { excludeTags("claude", "ai") }
                    jvmArgumentProviders.add(applicationJar)
                    // Each test has its own home and database, so they can run at the same time
                    systemProperty("junit.jupiter.execution.parallel.enabled", true)
                    systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
                    systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
                    systemProperty("junit.jupiter.execution.timeout.default", "3 m")
                }
            }
        }
    }
}

tasks.check {
    dependsOn(testing.suites.named("e2eTest"))
}

tasks.test {
    useJUnitPlatform { excludeTags("network") }
}

tasks.register<Test>("networkTest") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Tests that connect to Maven Central. Run after raising a version in Catalog.java"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("network") }
    outputs.upToDateWhen { false }
}

tasks.register<Test>("claudeE2e") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "End-to-end tests with the real Claude Code. Run before a release. Needs claude, tmux and Docker"
    val e2eTest = sourceSets.named("e2eTest").get()
    testClassesDirs = e2eTest.output.classesDirs
    classpath = e2eTest.runtimeClasspath
    useJUnitPlatform { includeTags("claude") }
    jvmArgumentProviders.add(applicationJar)
    systemProperty("junit.jupiter.execution.timeout.default", "3 m")
    // Show how the confirmation form really looks to whoever runs this
    testLogging.showStandardStreams = true
    outputs.upToDateWhen { false }
}

tasks.register<Test>("aiEval") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Lets a real AI answer questions with the tools, and counts right answers and calls. Uses your Claude Code login. Needs claude and Docker"
    val e2eTest = sourceSets.named("e2eTest").get()
    testClassesDirs = e2eTest.output.classesDirs
    classpath = e2eTest.runtimeClasspath
    useJUnitPlatform { includeTags("ai") }
    jvmArgumentProviders.add(applicationJar)
    // For example: -PaiModels=claude-haiku-5-5,claude-sonnet-5-6 -PaiTimes=3 -PaiOnly=low-stock,late-fee
    systemProperty("db-mcp.ai.models", providers.gradleProperty("aiModels").getOrElse("claude-sonnet-5-6"))
    systemProperty("db-mcp.ai.times", providers.gradleProperty("aiTimes").getOrElse("1"))
    systemProperty("db-mcp.ai.only", providers.gradleProperty("aiOnly").getOrElse(""))
    systemProperty("db-mcp.ai.report", layout.buildDirectory.dir("reports/ai-eval").get().asFile.path)
    testLogging.showStandardStreams = true
    outputs.upToDateWhen { false }
}
