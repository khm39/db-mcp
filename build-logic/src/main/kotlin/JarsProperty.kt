import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.process.CommandLineArgumentProvider

/** jarの場所を、システムプロパティで試験に渡す。中身が変わったときだけ、試験をやり直す。 */
class JarsProperty(@get:Input val name: String, @get:Classpath val jars: FileCollection) : CommandLineArgumentProvider {
    override fun asArguments() = listOf("-D$name=${jars.asPath}")
}
