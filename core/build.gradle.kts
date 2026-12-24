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
        // Tests that run real databases and the driver process. They need Docker
        register<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(project())
                implementation(project(":wire"))
                implementation(testFixtures(project()))
            }
            targets.configureEach {
                testTask {
                    shouldRunAfter(tasks.test)
                    // Each class has its own processes and containers, so running them at the same time does not mix them up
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
