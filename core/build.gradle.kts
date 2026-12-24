plugins {
    id("db-mcp.driver-tests-conventions")
    id("db-mcp.worker-jar-conventions")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":wire"))
    implementation(libs.jackson.dataformat.toml)

    testFixturesImplementation(libs.testcontainers.postgresql)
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
                    jvmArgumentProviders.add(JarsProperty("db-mcp.test.workerJar", files(configurations.workerJarFile)))
                }
            }
        }
    }
}

tasks.check {
    dependsOn(testing.suites.named("integrationTest"))
}
