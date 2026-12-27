package app.tsukumo.live

import android.app.AlertDialog
import android.content.DialogInterface
import app.tsukumo.live.anillo.PcmRingBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito
import java.io.File

/** El botón de borrar, su diálogo y los números que la pantalla y el README prometen. */
class RecordingSectionTest {
    @Test
    fun `cancelling the delete dialog keeps every recording`() = withDialog { clip, dialog, builder ->
        val cancel = ArgumentCaptor.forClass(DialogInterface.OnClickListener::class.java)
        Mockito.verify(builder).setNegativeButton(anyInt(), cancel.capture())

        cancel.value.onClick(dialog, DialogInterface.BUTTON_NEGATIVE)

        assertTrue(clip.isFile)
    }

    @Test
    fun `confirming the delete dialog removes the recordings`() = withDialog { clip, dialog, builder ->
        val confirm = ArgumentCaptor.forClass(DialogInterface.OnClickListener::class.java)
        Mockito.verify(builder).setPositiveButton(anyInt(), confirm.capture())
        assertTrue("nada se borra antes de confirmar", clip.isFile)

        confirm.value.onClick(dialog, DialogInterface.BUTTON_POSITIVE)

        assertTrue(!clip.exists())
    }

    @Test
    fun `the screen text states the durations and limits of the code`() {
        if (!BuildConfig.DEBUG) return
        MainActivityJvmHarness(stringsFolder = "values-es").use { h ->
            h.launch()

            val info = h.texts().map { it.toString() }.single { it.startsWith("Marcado") }
            val expected = listOf(
                "unos ${DetectionClip.PRE_SECONDS + DetectionClip.POST_SECONDS} s (hasta ${DetectionClip.MAX_FILES} clips)",
                "casilla: ${NearMissClip.plan.totalBytes / BYTES_PER_SECOND} s (hasta ${NearMissClip.MAX_FILES} clips, " +
                    "${NearMissClip.MAX_BYTES / MB} MB, ${NearMissClip.MAX_AGE_MS / DAY_MS} días)",
                "volcados de $RING_SECONDS s (hasta 5)",
                "(hasta ${AmbientCapture.MAX_BYTES / MB} MB)",
            )
            for (part in expected) assertTrue("falta «$part» en: $info", part in info)
        }
    }

    @Test
    fun `the readme states the length of a dump`() {
        val readme = listOf(File("../README.md"), File("README.md"), File("android/README.md"))
            .first { it.isFile && "DUMP_AUDIO" in it.readText() }
            .readText()

        val seconds = Regex("los últimos (\\d+) s al recibir").find(readme)!!.groupValues[1]

        assertEquals(RING_SECONDS, seconds.toInt())
    }

    private fun withDialog(block: (File, AlertDialog, AlertDialog.Builder) -> Unit) {
        if (!BuildConfig.DEBUG) return
        try {
            MainActivityJvmHarness().use { h ->
                val clip = File(h.context.filesDir, "detections/det-1-0.990.wav")
                clip.parentFile!!.mkdirs()
                clip.writeText("x")
                Mockito.doReturn(h.context.filesDir).`when`(h.activity).filesDir
                h.launch()

                h.clickButton(h.string(R.string.recording_delete))

                val dialog = h.dialogs.single()
                block(clip, dialog, h.dialogState(dialog).builder!!)
            }
        } finally {
            // La marca del borrado es del proceso.
            DebugRecordings.deletedAtNanos = null
        }
    }

    private companion object {
        val RING_SECONDS = maxOf(PcmRingBuffer.CAPTURE_SECONDS, PcmRingBuffer.LIVE_BUFFER_SECONDS)
        val BYTES_PER_SECOND = PcmRingBuffer.SAMPLE_RATE * PcmRingBuffer.BYTES_PER_SAMPLE
        const val MB = 1024 * 1024
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
