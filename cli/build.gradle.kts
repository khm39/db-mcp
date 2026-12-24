plugins {
    id("dbmcp.driver-tests-conventions")
    id("dbmcp.fat-jar-conventions")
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
    runtimeOnly(libs.slf4j.nop)

    workerJar(project(":worker"))
}

// ドライバ用プロセスのjarを、そのまま中に入れる
tasks.processResources {
    from(workerJarFile)
}

tasks.shadowJar {
    archiveBaseName = "dbmcp"
    manifest {
        attributes("Main-Class" to "com.kuraft.dbmcp.cli.Main")
    }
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
