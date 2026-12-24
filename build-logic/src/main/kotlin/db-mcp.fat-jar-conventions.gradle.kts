import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

// 依存する部品も中に入れた、1つのjarを作るモジュールの設定
plugins {
    id("db-mcp.java-conventions")
    id("com.gradleup.shadow")
}

tasks.named<ShadowJar>("shadowJar") {
    archiveBaseName = "db-mcp-${project.name}"
    archiveClassifier = ""
    archiveVersion = ""
    mergeServiceFiles()
    // 同じ名前のファイルは先のものを使う。サービスの一覧だけは、まとめるために両方を渡す
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
}

tasks.named("assemble") {
    dependsOn(tasks.named("shadowJar"))
}
