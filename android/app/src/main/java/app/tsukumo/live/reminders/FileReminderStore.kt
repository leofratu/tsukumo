package app.tsukumo.live.reminders

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Estado de recordatorios en almacenamiento protegido por dispositivo
 * (legible antes del primer desbloqueo tras reiniciar). Escribe a un temporal
 * con `fsync` y lo reemplaza de forma atómica; un archivo corrupto o ilegible
 * no tumba el hilo que lo lee.
 */
class FileReminderStore(
    private val directory: File,
    private val fileName: String = FILE_NAME,
) : ReminderStore {
    @Synchronized
    override fun load(): ReminderState {
        val file = File(directory, fileName)
        if (!file.isFile) return ReminderState()
        return try {
            ReminderStateCodec.decode(file.readText(Charsets.UTF_8)) ?: ReminderState()
        } catch (_: IOException) {
            ReminderState()
        } catch (_: RuntimeException) {
            ReminderState()
        } catch (_: OutOfMemoryError) {
            ReminderState()
        }
    }

    @Synchronized
    override fun save(state: ReminderState): Boolean {
        val body = ReminderStateCodec.encode(state).toByteArray(Charsets.UTF_8)
        val target = File(directory, fileName)
        val tmp = File(directory, "$fileName.tmp")
        try {
            if (!directory.isDirectory && !directory.mkdirs()) return false
            FileOutputStream(tmp).use { stream ->
                stream.write(body)
                stream.flush()
                stream.fd.sync()
            }
            restrict(tmp)
            val moved = try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
                true
            } catch (_: IOException) {
                false
            } catch (_: UnsupportedOperationException) {
                false
            }
            val placed = moved || tmp.renameTo(target)
            tmp.delete()
            if (!placed) return false
            restrict(target)
            return true
        } catch (_: IOException) {
            runCatching { tmp.delete() }
        } catch (_: RuntimeException) {
            runCatching { tmp.delete() }
        } catch (_: OutOfMemoryError) {
            runCatching { tmp.delete() }
        }
        return false
    }

    private fun restrict(file: File) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }

    companion object {
        const val FILE_NAME = "recordatorios-app.v1"
    }
}
