package app.tsukumo.live

import app.tsukumo.live.webrtc.palabraActivacion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the format strings against the arguments the code passes. The first
 * failure this catches is a `%f` specifier being formatted with a String,
 * which throws IllegalFormatConversionException at runtime.
 */
class StringResourcesTest {
    @Test
    fun `format specifiers match the arguments used by the activity and service`() {
        val strings = loadStrings("values-es")

        val lastDetection = String.format(
            Locale.US,
            strings.getValue("last_detection"),
            "0.98",
        )
        assertTrue("last_detection lost the score: $lastDetection", lastDetection.contains("0.98"))

        assertEquals("7", String.format(Locale.US, strings.getValue("count_label"), 7))
        assertTrue(
            String.format(Locale.US, strings.getValue("notification_detections"), 3)
                .contains("3"),
        )
        assertTrue(
            String.format(Locale.US, strings.getValue("threshold_label"), "0.99")
                .contains("0.99"),
        )
        val model = BuildConfig.WAKE_MODEL.split('_')
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
        assertTrue(strings.getValue("subtitle").contains(model))
        assertTrue(strings.getValue("notification_text").contains(model))
        assertTrue(strings.getValue("howto").contains(model))
        assertTrue(strings.getValue("howto").contains("asistente"))
        assertTrue(strings.getValue("notification_channel_name").contains(model))
        assertTrue(strings.getValue("assistant_status_missing").contains("Asistente"))
        assertTrue(strings.getValue("assistant_button").contains("asistente"))
        assertTrue(strings.getValue("resume_pending").contains("desbloquear"))
        assertEquals("No reanudar la escucha", strings.getValue("cancel_resume"))
        assertTrue(strings.getValue("session_body").contains("red"))
        assertEquals("Cerrar", strings.getValue("session_close"))
        assertEquals("Enrolar", strings.getValue("enroll_button"))
        assertTrue(strings.getValue("enroll_revoked").contains("no enrolado"))
        assertTrue(strings.getValue("core_missing_notice").contains("Core"))
        assertEquals("Cancelar", strings.getValue("unenroll_confirm_cancel"))
        assertTrue(strings.getValue("unenroll_confirm_message").contains("registrar"))
        assertTrue(strings.getValue("enroll_saved").contains("%1\$s"))
        assertTrue(
            String.format(Locale.US, strings.getValue("dev_webrtc_url_saved"), "http://127.0.0.1:8765")
                .contains("127.0.0.1"),
        )
        assertTrue(
            String.format(Locale.US, strings.getValue("dev_webrtc_status"), "IDLE")
                .contains("IDLE"),
        )
        assertTrue(
            String.format(Locale.US, strings.getValue("dev_webrtc_status_detail"), "LIVE", "ok")
                .contains("LIVE"),
        )
    }

    @Test
    fun `spanish strings mirror the default keys and format specifiers`() {
        val default = loadStrings()
        val spanish = loadStrings("values-es")

        assertEquals(default.keys, spanish.keys)
        val specifier = Regex("%\\d+\\$[sd]")
        for ((name, text) in default) {
            assertEquals(
                name,
                specifier.findAll(text).map { it.value }.sorted().toList(),
                specifier.findAll(spanish.getValue(name)).map { it.value }.sorted().toList(),
            )
        }
    }

    @Test
    fun `english strings name the wake word of the built model`() {
        val english = loadStrings()
        val model = BuildConfig.WAKE_MODEL.split('_')
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }

        val keys = listOf(
            "subtitle",
            "notification_text",
            "notification_channel_name",
            "howto",
            "dev_webrtc_toggle",
        )
        for (key in keys) {
            val text = english.getValue(key)
            assertTrue("$key: $text", text.contains(model))
        }
    }

    @Test
    fun `visible brand strings name Tsukumo and howto stays brand-free`() {
        val brandKeys = listOf(
            "notification_title",
            "notification_stopped",
            "notification_permission_missing",
            "assistant_button",
            "session_title",
            "unenroll_confirm_message",
        )
        val brand = "Tsukumo"
        val wakePhrase = BuildConfig.WAKE_WORD
        val allowsBrand = palabraActivacion(wakePhrase).equals(brand, ignoreCase = true)
        for (folder in listOf("values", "values-es")) {
            val strings = loadStrings(folder)
            assertEquals("Tsukumo", strings.getValue("app_name"))
            for (key in brandKeys) {
                val text = strings.getValue(key)
                assertTrue("$folder/$key: $text", text.contains("Tsukumo"))
                assertFalse("$folder/$key: $text", text.contains("Jarvis"))
            }
            for ((key, text) in strings) {
                if (key in brandKeys || key == "app_name") continue
                val withoutWake = if (allowsBrand) text.replace(wakePhrase, "") else text
                assertFalse("$folder/$key: $text", withoutWake.contains(brand))
            }
            val howto = strings.getValue("howto")
            assertFalse("$folder/howto: $howto", howto.contains("Elegir Jarvis"))
            assertFalse("$folder/howto: $howto", howto.contains("Choose Jarvis"))
        }
    }

    private fun loadStrings(folder: String = "values"): Map<String, String> {
        val candidates = listOf(
            File("src/main/res/$folder/strings.xml"),
            File("app/src/main/res/$folder/strings.xml"),
            File("../app/src/main/res/$folder/strings.xml"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("$folder/strings.xml not found from ${File(".").absolutePath}")
        // The strings that name the wake word come with the built model.
        val wakeWord = File(
            System.getProperty("wakeModel.dir"),
            "res/$folder/wake_word_strings.xml",
        )
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val strings = mutableMapOf<String, String>()
        for (source in listOf(file, wakeWord)) {
            val nodes = builder.parse(source).getElementsByTagName("string")
            for (index in 0 until nodes.length) {
                val element = nodes.item(index)
                val name = element.attributes.getNamedItem("name").nodeValue
                strings[name] = element.textContent
            }
        }
        return strings
    }
}
