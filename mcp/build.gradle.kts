plugins {
    id("db-mcp.java-conventions")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":wire"))
    implementation(libs.mcp)
}
