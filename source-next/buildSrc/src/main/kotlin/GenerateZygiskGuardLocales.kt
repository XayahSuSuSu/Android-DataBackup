import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory

private typealias LocaleStrings = Map<String, String>

abstract class GenerateZygiskGuardLocales : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val translations: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val template: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    private val mLocaleTag = Regex("""[a-z]{2,3}(?:-[A-Za-z]{4})?(?:-[A-Z]{2}|-\d{3})?""")
    private val mEscapes = Regex("""\\([ntr"'\\@?])""")
    private val mSpaces = Regex("""[\s\p{Z}]+""")

    private val mResourceKeyByField = listOf(
        "name",
        "description",
        "unsupported_android",
        "unsupported_arch",
        "missing_libraries",
        "update_failed",
        "enable_zygisk",
        "session_locks",
    ).associateWith { "zygisk_guard_module_$it" }

    @TaskAction
    fun generate() {
        val stringsByLocale = readTranslations()
        val configs = resolveLocaleConfigs(stringsByLocale)
        val output = outputDirectory.get().asFile
        writeLocaleFiles(directory = output.resolve("locales"), configs = configs)
        writeModuleProperties(file = output.resolve("module.prop"), fields = configs.getValue("en"))
    }

    @Suppress("NewApi")
    private fun readTranslations(): Map<String, LocaleStrings> {
        val parser = DocumentBuilderFactory.newDefaultInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        val files = translations.files
        val defaults = files.single { it.parentFile.name == "values" }
        return buildMap {
            for (file in files) {
                val tag = getLocaleTag(file.parentFile.name) ?: continue
                put(tag, readStrings(file = file, parser = parser))
            }
            // The app's default strings provide the English fallback.
            put("en", readStrings(file = defaults, parser = parser))
        }
    }

    private fun getLocaleTag(directory: String): String? {
        // Convert Android locale qualifiers to standard language tags.
        val qualifier = directory.removePrefix("values-")
        val tag = if (qualifier.startsWith("b+")) {
            qualifier.removePrefix("b+").replace(oldChar = '+', newChar = '-')
        } else {
            qualifier.replace(oldValue = "-r", newValue = "-")
        }
        if (mLocaleTag.matches(tag).not()) {
            return null
        }
        return Locale.forLanguageTag(tag).toLanguageTag().lowercase()
    }

    private fun readStrings(file: File, parser: DocumentBuilder): LocaleStrings {
        val nodes = parser.parse(file).getElementsByTagName("string")
        return buildMap {
            for (index in 0 until nodes.length) {
                val node = nodes.item(index)
                val key = node.attributes.getNamedItem("name")?.nodeValue ?: continue
                if (key != "app_name" && key !in mResourceKeyByField.values) {
                    continue
                }
                val value = toSingleLine(node.textContent)
                if (value.isNotEmpty()) {
                    put(key, value)
                }
            }
        }
    }

    private fun toSingleLine(text: String): String {
        // The installer reads one key=value pair per line.
        val unescaped = mEscapes.replace(text.trim().removeSurrounding("\"")) { match ->
            when (val escaped = match.groupValues[1]) {
                "n", "t", "r" -> " "
                else -> escaped
            }
        }
        return unescaped.replace(regex = mSpaces, replacement = " ").trim()
    }

    private fun resolveLocaleConfigs(stringsByLocale: Map<String, LocaleStrings>): Map<String, LocaleStrings> {
        val defaults = stringsByLocale.getValue("en")
        // Include a locale only if it has at least one translated module string.
        val translated = stringsByLocale.filterValues { strings -> mResourceKeyByField.values.any { it in strings } }
        return translated.mapValues { (tag, strings) ->
            val base = stringsByLocale[tag.substringBefore('-')].orEmpty()
            // Missing fields fall back to the base language, then English.
            val merged = defaults + base + strings
            val appName = merged.getValue("app_name")
            mResourceKeyByField.mapValues { (_, key) ->
                merged.getValue(key).replace(oldValue = "%1\$s", newValue = appName)
            }
        }
    }

    private fun writeModuleProperties(file: File, fields: LocaleStrings) {
        val metadata = template.get().asFile.readText()
            .replace(oldValue = "{name}", newValue = fields.getValue("name"))
            .replace(oldValue = "{description}", newValue = fields.getValue("description"))
        file.writeText(metadata)
    }

    private fun writeLocaleFiles(directory: File, configs: Map<String, LocaleStrings>) {
        directory.mkdirs()
        for ((tag, fields) in configs) {
            val content = fields.entries.joinToString(separator = "") { (key, value) -> "$key=$value\n" }
            directory.resolve("$tag.conf").writeText(content)
        }
        // Keep obsolete locale files out of the next ZIP.
        for (file in directory.listFiles().orEmpty()) {
            if (file.extension == "conf" && file.nameWithoutExtension !in configs) {
                check(file.delete()) { "Cannot remove obsolete translation $file" }
            }
        }
    }
}
