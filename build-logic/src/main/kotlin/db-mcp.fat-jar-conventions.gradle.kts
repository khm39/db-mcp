import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

// 依存する部品も中に入れた、1つのjarを作るモジュールの設定
plugins {
    id("db-mcp.java-conventions")
    id("com.gradleup.shadow")
}

val apache = "apache-2.0.txt"
val thirdPartyLicenses = tasks.register<ThirdPartyLicenses>("thirdPartyLicenses") {
    jars.from(configurations.named("runtimeClasspath").map { classpath ->
        classpath.incoming.artifactView { componentFilter { it is ModuleComponentIdentifier } }.files
    })
    texts = rootProject.layout.projectDirectory.dir("third-party-licenses")
    missing = mapOf(
        "asm" to "asm.txt",
        "error_prone_annotations" to apache,
        "gson" to apache,
        "itu" to apache,
        "json-schema-validator" to apache,
        "jspecify" to apache,
        "mcp" to "mcp.txt",
        "mcp-core" to "mcp.txt",
        "mcp-json-jackson3" to "mcp.txt",
        "picocli" to apache,
        "plexus-interpolation" to apache,
        "reactive-streams" to "reactive-streams.txt",
        "snakeyaml-engine" to apache,
    )
    output = layout.buildDirectory.dir("third-party-licenses")
}

tasks.named<ShadowJar>("shadowJar") {
    archiveBaseName = "db-mcp-${project.name}"
    archiveClassifier = ""
    archiveVersion = ""
    mergeServiceFiles()
    // 部品の表示は、部品ごとに分けて META-INF/licenses に入れる
    exclude(ThirdPartyLicenses.NOTICES)
    from(thirdPartyLicenses) { into("META-INF/licenses") }
    from(rootProject.files("LICENSE", "NOTICE"))
    // 同じ名前のファイルは先のものを使う。サービスの一覧だけは、まとめるために両方を渡す
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
}

tasks.named("assemble") {
    dependsOn(tasks.named("shadowJar"))
}
