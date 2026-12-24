plugins {
    id("db-mcp.driver-tests-conventions")
    `java-test-fixtures`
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
    implementation(project(":wire"))
    implementation(libs.jackson.dataformat.toml)

    testFixturesImplementation(libs.testcontainers.postgresql)

    workerJar(project(":worker"))
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            dependencies {
                implementation(testFixtures(project()))
                implementation(libs.jsqlparser)
            }
        }
        // 本物のDBとドライバ用プロセスを動かす試験。Dockerが要る
        register<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(project())
                implementation(project(":wire"))
                implementation(testFixtures(project()))
            }
            targets.configureEach {
                testTask {
                    shouldRunAfter(tasks.test)
                    // クラスごとにプロセスもコンテナも分かれるので、同時に流しても混ざらない
                    maxParallelForks = 3
                    forkEvery = 1
                    jvmArgumentProviders.add(JarsProperty("db-mcp.test.workerJar", files(workerJarFile)))
                }
            }
        }
    }
}

tasks.check {
    dependsOn(testing.suites.named("integrationTest"))
}
