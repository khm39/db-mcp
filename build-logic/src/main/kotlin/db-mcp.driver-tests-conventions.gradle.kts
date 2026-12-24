// For modules whose tests use real JDBC drivers. The drivers are not on the test classpath. The tests only get their locations
plugins {
    id("db-mcp.java-conventions")
}

val libs = the<VersionCatalogsExtension>().named("libs")

val drivers = configurations.dependencyScope("drivers")
val driverJars = configurations.resolvable("driverJars") {
    extendsFrom(drivers.get())
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    drivers(libs.findBundle("drivers").get())
}

tasks.withType<Test>().configureEach {
    jvmArgumentProviders.add(JarsProperty("db-mcp.test.drivers", files(driverJars)))
}
