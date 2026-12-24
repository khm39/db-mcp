// For modules that receive the jar of the driver process (shadowJar of worker) as workerJarFile
plugins {
    id("db-mcp.java-conventions")
}

val workerJar = configurations.dependencyScope("workerJar")
configurations.resolvable("workerJarFile") {
    extendsFrom(workerJar.get())
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.SHADOWED))
    }
}

dependencies {
    workerJar(project(":worker"))
}
