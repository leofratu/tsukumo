package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Android ofrece en los ajustes de idioma por app lo que declara
 * `locales_config.xml`; tiene que ser lo mismo que trae textos.
 */
class LocaleConfigTest {
    private val main = listOf("src/main", "app/src/main", "../app/src/main")
        .map(::File)
        .first { it.isDirectory }

    // `res/values` es el inglés: el idioma por defecto para quien no elige es o en.
    private val defaultLocale = "en"

    @Test
    fun `declared locales have a folder of strings except the default`() {
        val translated = File(main, "res").listFiles().orEmpty()
            .filter { it.name.startsWith("values-") && File(it, "strings.xml").isFile }
            .map { it.name.removePrefix("values-").replace("-r", "-") }
        val declared = attributes("res/xml/locales_config.xml", "locale", "android:name")

        assertEquals(
            declared.filter { it != defaultLocale }.sorted(),
            translated.sorted(),
        )
        assertTrue(File(main, "res/values/strings.xml").isFile)
    }

    @Test
    fun `manifest points to the locale config`() {
        assertEquals(
            listOf("@xml/locales_config"),
            attributes("AndroidManifest.xml", "application", "android:localeConfig"),
        )
    }

    private fun attributes(path: String, tag: String, attribute: String): List<String> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(main, path))
            .getElementsByTagName(tag)
        return (0 until nodes.length).map {
            nodes.item(it).attributes.getNamedItem(attribute)?.nodeValue.orEmpty()
        }
    }
}
