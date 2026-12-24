import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

// For modules that build a single jar with all dependencies inside
plugins {
    id("db-mcp.java-conventions")
    id("com.gradleup.shadow")
}

tasks.named<ShadowJar>("shadowJar") {
    archiveBaseName = "db-mcp-${project.name}"
    archiveClassifier = ""
    archiveVersion = ""
    mergeServiceFiles()
    // Of files with the same name, the first one is used. Only for the lists of services are both passed on, so that they can be merged
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
}

tasks.named("assemble") {
    dependsOn(tasks.named("shadowJar"))
}
