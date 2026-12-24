import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.process.CommandLineArgumentProvider

/** Passes the locations of jars to the tests in a system property. Runs the tests again only if the content has changed. */
class JarsProperty(@get:Input val name: String, @get:Classpath val jars: FileCollection) : CommandLineArgumentProvider {
    override fun asArguments() = listOf("-D$name=${jars.asPath}")
}
