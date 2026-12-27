package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileReminderStoreRecoveryTest {
    private fun tempDir(): File = Files.createTempDirectory("reminder-store-test").toFile()

    private fun deleteTree(file: File) {
        if (file.isDirectory) file.listFiles()?.forEach(::deleteTree)
        file.delete()
    }

    @Test
    fun `save and load round trip in a temporary directory without leaving a temp file`() {
        val dir = tempDir()
        try {
            val store = FileReminderStore(dir, "prueba.v1")
            val state = ReminderState(
                entries = listOf(
                    ReminderEntry(
                        ocurrencia = "prueba:5",
                        tipo = ReminderType.ALARMA,
                        texto = "con \"comillas\"\ny salto",
                        vencimiento = 5,
                        triggerAtMillis = 1_700_000_060_000,
                        phase = EntryPhase.SCHEDULED,
                    ),
                    ReminderEntry(
                        ocurrencia = "sonando:6",
                        tipo = ReminderType.TEMPORIZADOR,
                        texto = "horno",
                        vencimiento = 6,
                        triggerAtMillis = 1_700_000_000_000,
                        phase = EntryPhase.SOUNDING,
                        startedAtMillis = 1_700_000_000_000,
                    ),
                    ReminderEntry(
                        ocurrencia = "terminada:7",
                        tipo = ReminderType.ALARMA,
                        texto = "ya sonó",
                        vencimiento = 7,
                        triggerAtMillis = 1_700_000_000_000,
                        phase = EntryPhase.DONE,
                        endedAtMillis = 1_700_000_010_000,
                    ),
                ),
            )
            store.save(state)
            assertEquals(state, store.load())
            assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `one corrupt line does not drop the rest of the state`() {
        val dir = tempDir()
        try {
            val store = FileReminderStore(dir, "prueba.v1")
            val state = ReminderState(
                entries = listOf(
                    ReminderEntry("uno:1", ReminderType.ALARMA, "uno", 1, 10_000, EntryPhase.SCHEDULED),
                    ReminderEntry("dos:2", ReminderType.ALARMA, "dos", 2, 20_000, EntryPhase.SCHEDULED),
                ),
            )
            store.save(state)
            val file = File(dir, "prueba.v1")
            val broken = file.readText().replaceFirst("\nE\t", "\nE\trota-no-base64\nE\t")
            file.writeText(broken)
            val loaded = store.load()
            assertEquals(2, loaded.entries.size)
            assertEquals(setOf("uno:1", "dos:2"), loaded.entries.map { it.ocurrencia }.toSet())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `saving into an unusable path reports failure and never throws`() {
        val dir = tempDir()
        try {
            val fileAsDir = File(dir, "no-es-carpeta").apply { writeText("x") }
            val store = FileReminderStore(fileAsDir, "prueba.v1")
            assertFalse(store.save(ReminderState()))
            assertFalse(fileAsDir.isDirectory)
        } finally {
            deleteTree(dir)
        }
    }
}
