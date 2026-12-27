package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.io.File
import java.io.FileInputStream
import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.Path

class FileReminderStoreAtomicityTest {
    private fun tempDir(): File = Files.createTempDirectory("reminder-store-test").toFile()

    private fun deleteTree(file: File) {
        if (file.isDirectory) file.listFiles()?.forEach(::deleteTree)
        file.delete()
    }

    @Test
    fun `default file name round trips and creates the directory`() {
        val base = tempDir()
        val dir = File(base, "sub/no-existe")
        try {
            val store = FileReminderStore(dir)
            val state = ReminderState(serverOffsetMs = 123)
            assertTrue(store.save(state))
            assertEquals(state, store.load())
            assertTrue(File(dir, FileReminderStore.FILE_NAME).isFile)
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun `missing file and unrecognised header load as empty state`() {
        val dir = tempDir()
        try {
            val store = FileReminderStore(dir, "prueba.v1")
            assertEquals(ReminderState(), store.load())
            val file = File(dir, "prueba.v1")
            file.writeText("otro-formato\n")
            assertTrue(store.load().entries.isEmpty())
            assertEquals(0L, store.load().serverOffsetMs)
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `an unreadable file loads as empty state without throwing`() {
        val dir = tempDir()
        val file = File(dir, "prueba.v1")
        try {
            file.writeText("v2\n")
            assertTrue(file.setReadable(false, false))
            assertEquals(ReminderState(), FileReminderStore(dir, "prueba.v1").load())
        } finally {
            file.setReadable(true, true)
            deleteTree(dir)
        }
    }

    @Test
    fun `load turns a runtime failure or an out of memory into empty state`() {
        val dir = tempDir()
        val file = File(dir, "prueba.v1").apply { writeText("v2\n") }
        try {
            for (error in listOf<Throwable>(SecurityException("denegado"), OutOfMemoryError("sin memoria"))) {
                val streams = Mockito.mockConstruction(FileInputStream::class.java) { _, _ -> throw error }
                try {
                    assertEquals(ReminderState(), FileReminderStore(dir, "prueba.v1").load())
                } finally {
                    streams.close()
                }
            }
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `an unsupported atomic move falls back to rename and saves`() {
        val dir = tempDir()
        val store = FileReminderStore(dir, "prueba.v1")
        val files = Mockito.mockStatic(Files::class.java, Mockito.CALLS_REAL_METHODS)
        try {
            val moveVerification = object : org.mockito.MockedStatic.Verification {
                override fun apply() {
                    Files.move(
                        Mockito.any(Path::class.java),
                        Mockito.any(Path::class.java),
                        Mockito.any(CopyOption::class.java),
                        Mockito.any(CopyOption::class.java),
                    )
                }
            }
            files.`when`<Path>(moveVerification)
                .thenThrow(UnsupportedOperationException("move no soportado"))
            assertTrue(store.save(ReminderState(serverOffsetMs = 9)))
            assertEquals(9L, store.load().serverOffsetMs)
        } finally {
            files.close()
            deleteTree(dir)
        }
        assertFalse(File(dir, "prueba.v1.tmp").exists())
    }

    @Test
    fun `writing into a non writable directory fails cleanly`() {
        val dir = tempDir()
        try {
            val store = FileReminderStore(dir, "prueba.v1")
            dir.setWritable(false, false)
            assertFalse(store.save(ReminderState(serverOffsetMs = 5)))
            dir.setWritable(true, true)
            assertFalse(File(dir, "prueba.v1.tmp").exists())
        } finally {
            dir.setWritable(true, true)
            deleteTree(dir)
        }
    }

    @Test
    fun `a save interrupted by a runtime failure or out of memory returns false`() {
        val base = tempDir()
        try {
            val runtimeFail = object : File(base, "runtime") {
                override fun isDirectory(): Boolean = throw IllegalStateException("disco")
            }
            assertFalse(FileReminderStore(runtimeFail, "prueba.v1").save(ReminderState()))
            val oomFail = object : File(base, "oom") {
                override fun isDirectory(): Boolean = throw OutOfMemoryError("sin memoria")
            }
            assertFalse(FileReminderStore(oomFail, "prueba.v1").save(ReminderState()))
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun `moving onto a non empty directory fails without leaving the temporary file`() {
        val dir = tempDir()
        try {
            val target = File(dir, "prueba.v1").apply { mkdirs() }
            File(target, "ocupado").writeText("x")
            val store = FileReminderStore(dir, "prueba.v1")
            assertFalse(store.save(ReminderState(serverOffsetMs = 7)))
            assertFalse(File(dir, "prueba.v1.tmp").exists())
        } finally {
            deleteTree(dir)
        }
    }
}
