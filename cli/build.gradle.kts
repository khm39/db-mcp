plugins {
    id("db-mcp.driver-tests-conventions")
    id("db-mcp.fat-jar-conventions")
}

val workerJar = configurations.dependencyScope("workerJar")
val workerJarFile = configurations.resolvable("workerJarFile") {
    extendsFrom(workerJar.get())
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.SHADOWED))
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":mcp"))
    implementation(project(":wire"))
    implementation(libs.jackson.databind)
    implementation(libs.maven.resolver.supplier)
    implementation(libs.picocli)
    runtimeOnly(libs.slf4j.nop)

    workerJar(project(":worker"))
}

// ドライバ用プロセスのjarを、そのまま中に入れる
tasks.processResources {
    from(workerJarFile)
}

tasks.shadowJar {
    archiveBaseName = "db-mcp"
    manifest {
        attributes("Main-Class" to "com.kuraft.dbmcp.cli.Main")
    }
}

testing {
    suites {
        // できあがったjarを、利用者と同じように端末とMCPのクライアントから動かす試験。Dockerが要る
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
                    jvmArgumentProviders.add(JarsProperty("db-mcp.test.jar", files(tasks.shadowJar)))
                    // 試験はそれぞれ自分のホームとDBを持つので、同時に流せる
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
    description = "Maven Centralにつなぐ試験。Catalog.java の版を上げたときに流す"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("network") }
    outputs.upToDateWhen { false }
}

tasks.register<Exec>("claudeE2e") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "本物のClaude Codeとの通しの試験。リリースの前に流す。claude、tmux、python3、Docker が要る"
    val jar = tasks.shadowJar.flatMap { it.archiveFile }
    val drivers = files(configurations.named("driverJars"))
    val database = rootProject.layout.projectDirectory.file("core/src/testFixtures/resources/com/kuraft/dbmcp/core/worker/postgresql.sql")
    inputs.files(jar, drivers)
    commandLine("python3", rootProject.file("dev/e2e_claude.py").path)
    argumentProviders.add {
        listOf(jar.get().asFile.path, drivers.single { it.name.startsWith("postgresql-") }.path, database.asFile.path)
    }
}
