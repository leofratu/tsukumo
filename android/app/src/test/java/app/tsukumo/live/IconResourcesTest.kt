package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * El ícono adaptable y el de las notificaciones son resources: esta prueba
 * lee los XML y el manifest para que no vuelvan a quedar desalineados.
 */
class IconResourcesTest {
    private val main = listOf("src/main", "app/src/main", "../app/src/main")
        .map(::File)
        .first { it.isDirectory }

    @Test
    fun `adaptive icon has background foreground and monochrome layers`() {
        val adaptive = parse("res/mipmap-anydpi-v26/ic_launcher.xml")
        assertEquals("adaptive-icon", adaptive.documentElement.tagName)

        val layers = children(adaptive.documentElement)
        assertEquals(
            listOf("background", "foreground", "monochrome"),
            layers.map { it.tagName },
        )
        assertEquals(
            listOf("@color/ic_launcher_background", "@drawable/ic_launcher_foreground", "@drawable/ic_launcher_monochrome"),
            layers.map { it.attributes.getNamedItem("android:drawable")?.nodeValue },
        )

        val background = parse("res/values/ic_launcher_background.xml")
        val color = background.getElementsByTagName("color").item(0)
        assertEquals("ic_launcher_background", color.attributes.getNamedItem("name")?.nodeValue)
        assertEquals("#232B5C", color.textContent.trim())

        for (name in listOf("ic_launcher_foreground", "ic_launcher_monochrome")) {
            val vector = parse("res/drawable/$name.xml").documentElement
            assertEquals("vector", vector.tagName)
            assertEquals("108dp", vector.attributes.getNamedItem("android:width")?.nodeValue)
            assertEquals("108dp", vector.attributes.getNamedItem("android:height")?.nodeValue)
            assertEquals("108", vector.attributes.getNamedItem("android:viewportWidth")?.nodeValue)
            assertEquals("108", vector.attributes.getNamedItem("android:viewportHeight")?.nodeValue)
        }
    }

    @Test
    fun `monochrome layer is a single color silhouette with transparent background`() {
        val vector = parse("res/drawable/ic_launcher_monochrome.xml").documentElement
        val paths = vector.getElementsByTagName("path")
        assertTrue("monochrome without paths", paths.length > 0)
        val fills = (0 until paths.length).map { index ->
            val path = paths.item(index)
            val fill = path.attributes.getNamedItem("android:fillColor")?.nodeValue
            assertTrue(
                "path $index paints with a stroke: ${path.attributes.getNamedItem("android:strokeColor")?.nodeValue}",
                path.attributes.getNamedItem("android:strokeColor") == null,
            )
            fill
        }.toSet()
        assertEquals(1, fills.size)
        assertFalse("monochrome must not paint the full canvas", fills.single().isNullOrBlank())
        for (index in 0 until paths.length) {
            val data = paths.item(index).attributes.getNamedItem("android:pathData")?.nodeValue.orEmpty()
            assertFalse("background rect in monochrome: $data", data.startsWith("M0,0"))
            assertFalse("background rect in monochrome: $data", data.startsWith("M0 0"))
        }
    }

    @Test
    fun `notification icon is a 24dp white vector on transparent background`() {
        val vector = parse("res/drawable/ic_stat_lantern.xml").documentElement
        assertEquals("vector", vector.tagName)
        assertEquals("24dp", vector.attributes.getNamedItem("android:width")?.nodeValue)
        assertEquals("24dp", vector.attributes.getNamedItem("android:height")?.nodeValue)
        assertEquals("24", vector.attributes.getNamedItem("android:viewportWidth")?.nodeValue)
        assertEquals("24", vector.attributes.getNamedItem("android:viewportHeight")?.nodeValue)
        val paths = vector.getElementsByTagName("path")
        assertTrue("notification icon without paths", paths.length > 0)
        for (index in 0 until paths.length) {
            val path = paths.item(index)
            assertEquals("#FFFFFF", path.attributes.getNamedItem("android:fillColor")?.nodeValue)
            val data = path.attributes.getNamedItem("android:pathData")?.nodeValue.orEmpty()
            assertFalse("background in notification icon: $data", data.startsWith("M0,0"))
            assertFalse("background in notification icon: $data", data.startsWith("M0 0"))
        }
    }

    @Test
    fun `notifications use their own small icon and manifest uses the adaptive one`() {
        val manifest = parse("AndroidManifest.xml").documentElement
        val app = manifest.getElementsByTagName("application").item(0)
        assertEquals("@mipmap/ic_launcher", app.attributes.getNamedItem("android:icon")?.nodeValue)
        assertEquals("@mipmap/ic_launcher", app.attributes.getNamedItem("android:roundIcon")?.nodeValue)

        val files = listOf(
            "java/app/tsukumo/live/ListeningNotifications.kt",
            "java/app/tsukumo/live/reminders/ReminderNotifications.kt",
        )
        val call = Regex("""setSmallIcon\(([^)]*)\)""")
        for (path in files) {
            val calls = call.findAll(File(main, path).readText()).map { it.groupValues[1].trim() }.toList()
            assertTrue("no setSmallIcon in $path", calls.isNotEmpty())
            assertEquals("$path", List(calls.size) { "R.drawable.ic_stat_lantern" }, calls)
        }

        assertFalse(
            "old launcher drawable still present",
            File(main, "res/drawable/ic_launcher.xml").exists(),
        )
    }

    private fun parse(path: String) = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File(main, path))

    private fun children(parent: org.w3c.dom.Element) =
        (0 until parent.childNodes.length)
            .map { parent.childNodes.item(it) }
            .filterIsInstance<org.w3c.dom.Element>()
}
