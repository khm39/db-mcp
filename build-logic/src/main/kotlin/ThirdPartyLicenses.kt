import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import javax.inject.Inject

/**
 * jarに入れる部品のライセンスと著作権の表示を、部品ごとのフォルダに集める。
 * 1つのjarにまとめると同じ名前の表示が上書きされて消えるので、分けて残す。ライセンスの本文が見つからない部品があれば失敗する。
 */
@CacheableTask
abstract class ThirdPartyLicenses : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val jars: ConfigurableFileCollection

    /** ライセンスの本文を中に持たない部品の名前と、代わりに入れるファイルの名前 */
    @get:Input
    abstract val missing: MapProperty<String, String>

    /** 代わりに入れるファイルの置き場所。「部品の名前-NOTICE.txt」があれば、部品が持つ表示に加えて入れる */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val texts: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @get:Inject
    abstract val archives: ArchiveOperations

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun collect() {
        files.delete { delete(output) }
        jars.forEach { jar ->
            val found = archives.zipTree(jar).matching { include(NOTICES) }
            val name = jar.nameWithoutExtension.replace(Regex("-\\d.*"), "")
            // NOTICEだけでは足りないので、ライセンスの本文があるかを見る
            val noLicense = found.matching { include(LICENSE) }.isEmpty
            val text = missing.get()[name]
            if (noLicense && text == null) {
                throw GradleException("${jar.name} にライセンスの本文がない。third-party-licenses/ に本文を置き、fat-jar-conventions の一覧に足す")
            }
            files.copy {
                from(found) { eachFile { path = path.removePrefix("META-INF/") } }
                if (noLicense) from(texts.file(text!!)) { rename { "LICENSE" } }
                from(texts.file("$name-NOTICE.txt"))
                into(output.dir(jar.nameWithoutExtension))
                includeEmptyDirs = false
            }
        }
    }

    companion object {
        private const val LICENSE = "META-INF/LICENSE*"

        /** 部品のjarの中で、ライセンスと著作権の表示がある場所 */
        val NOTICES = listOf(LICENSE, "META-INF/NOTICE*", "META-INF/*-LICENSE", "licenses/**")
    }
}
