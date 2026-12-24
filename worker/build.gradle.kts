plugins {
    id("db-mcp.fat-jar-conventions")
}

dependencies {
    implementation(project(":wire"))
}

tasks.shadowJar {
    manifest {
        attributes("Main-Class" to "com.kuraft.dbmcp.worker.WorkerMain")
    }
}
