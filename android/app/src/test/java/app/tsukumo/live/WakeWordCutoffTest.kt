package app.tsukumo.live

import app.tsukumo.live.ajustes.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

class WakeWordCutoffTest {
    private val modelAssets =
        File(System.getProperty("wakeModel.dir"), "assets/wakewords")

    @Test
    fun `the default cutoff is the one in the built model manifest`() {
        val manifest = manifest()
        assertEquals(manifest.cutoff, Settings.DEFAULT_THRESHOLD, 0.0001f)
        assertEquals("wakewords/${manifest.model}", WakeWordEngine.MODEL_ASSET)
        assertEquals("threshold_${manifest.model.removeSuffix(".tflite")}", Settings.KEY_THRESHOLD)
        assertEquals(manifest.window, Settings.DEFAULT_WINDOW)
        assertEquals(manifest.window, WakeWordDecision().windowSize)
        assertEquals(manifest.cutoff, WakeWordDecision().threshold, 0.0001f)
    }

    @Test
    fun `the app does not ship a wake word model outside the manifest`() {
        val roots = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
            File("../app/src/main/assets"),
        )
        val root = roots.firstOrNull { it.isDirectory }
            ?: error("main assets not found from ${File(".").absolutePath}")
        assertFalse("a model is packaged from main", File(root, "wakewords").exists())
        assertEquals(
            manifest().files.sorted(),
            modelAssets.list().orEmpty().filter { it.endsWith(".tflite") }.sorted(),
        )
    }

    @Test
    fun `the build config carries the wake word from the manifest`() {
        assertEquals(manifest().wakeWord, BuildConfig.WAKE_WORD)
    }

    @Test
    fun `the build config carries the manifest confirm block`() {
        val confirm = manifest().confirm
        assertEquals(confirm != null, BuildConfig.WAKE_CONFIRM)
        if (confirm == null) {
            assertEquals("", BuildConfig.WAKE_CONFIRM_MEL)
            assertEquals("", BuildConfig.WAKE_CONFIRM_EMBEDDING)
            assertEquals("", BuildConfig.WAKE_CONFIRM_CLASSIFIER)
            assertEquals(0f, BuildConfig.WAKE_CONFIRM_CUTOFF, 0f)
        } else {
            assertEquals(confirm.mel, BuildConfig.WAKE_CONFIRM_MEL)
            assertEquals(confirm.embedding, BuildConfig.WAKE_CONFIRM_EMBEDDING)
            assertEquals(confirm.classifier, BuildConfig.WAKE_CONFIRM_CLASSIFIER)
            assertEquals(confirm.cutoff, BuildConfig.WAKE_CONFIRM_CUTOFF, 0.000001f)
        }
    }

    private data class Confirm(
        val mel: String,
        val embedding: String,
        val classifier: String,
        val cutoff: Float,
    )

    private data class Manifest(
        val wakeWord: String,
        val model: String,
        val cutoff: Float,
        val window: Int,
        val confirm: Confirm?,
    ) {
        val files: List<String>
            get() = listOfNotNull(
                model,
                confirm?.mel,
                confirm?.embedding,
                confirm?.classifier,
            )
    }

    private fun manifest(): Manifest {
        val file = modelAssets.listFiles().orEmpty().single { it.extension == "json" }
        val name = file.name
        val text = file.readText()
        fun field(pattern: String, source: String = text): String =
            Regex(pattern).find(source)?.groupValues?.get(1)
                ?: error("$pattern missing in $name")
        val block = Regex(""""confirm"\s*:\s*\{([^}]*)\}""")
            .find(text)?.groupValues?.get(1)
        val confirm = block?.let { body ->
            Confirm(
                mel = field(""""mel"\s*:\s*"([^"]+)"""", body),
                embedding = field(""""embedding"\s*:\s*"([^"]+)"""", body),
                classifier = field(""""classifier"\s*:\s*"([^"]+)"""", body),
                cutoff = field("\"cutoff\"\\s*:\\s*([0-9.eE+-]+)", body).toFloat(),
            )
        }
        return Manifest(
            wakeWord = field(""""wake_word"\s*:\s*"([^"]+)""""),
            model = field(""""model"\s*:\s*"([^"]+)""""),
            cutoff = field(""""probability_cutoff"\s*:\s*([0-9.]+)""").toFloat(),
            window = field(""""sliding_window_size"\s*:\s*([0-9]+)""").toInt(),
            confirm = confirm,
        )
    }
}
