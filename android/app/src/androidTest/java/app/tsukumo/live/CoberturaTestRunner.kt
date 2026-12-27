package app.tsukumo.live

import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner
import app.tsukumo.live.ajustes.Settings

/**
 * Corredor unico de todas las pruebas instrumentadas. Comprueba el paquete
 * destino antes de que el corredor base cargue ninguna clase de prueba: contra
 * la app del dueño no llega a ejecutarse ni un inicializador ni un `@Before`.
 * Ademas deja puesta la marca de volumen de llamada para que medir cobertura no
 * cambie el volumen real de la tablet del dueño.
 */
class CoberturaTestRunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle?) {
        val packageName = targetContext.packageName
        if (!CoberturaTestPackage.allows(packageName)) {
            throw IllegalStateException(
                "Esta prueba toca datos reales del paquete $packageName. " +
                    "Córrela solo con ./cobertura.sh sobre la variante .cobertura.",
            )
        }
        markCallVolumeApplied(packageName)
        super.onCreate(arguments)
    }

    override fun onStart() {
        markCallVolumeApplied(targetContext.packageName)
        super.onStart()
    }

    private fun markCallVolumeApplied(packageName: String) {
        val saved = runCatching { Settings.setCallVolumeAppliedOnce(targetContext) }
            .getOrElse { error ->
                throw IllegalStateException(
                    "No se pudo guardar call_volume_applied_once en $packageName; " +
                        "abortado para no tocar el volumen real.",
                    error,
                )
            }
        val present = runCatching { Settings.callVolumeAppliedOnce(targetContext) }
            .getOrElse { error ->
                throw IllegalStateException(
                    "No se pudo leer call_volume_applied_once en $packageName; " +
                        "abortado para no tocar el volumen real.",
                    error,
                )
            }
        check(saved && present) {
            "No se pudo guardar call_volume_applied_once en $packageName; " +
                "abortado para no tocar el volumen real."
        }
    }
}
