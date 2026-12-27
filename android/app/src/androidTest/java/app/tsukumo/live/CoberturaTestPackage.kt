package app.tsukumo.live

/**
 * Nombre de paquete aceptado por las pruebas instrumentadas. Solo la variante
 * aislada [SUFFIX] es segura: correrlas contra la app del dueño borraría su
 * registro de Core, sus preferencias o su clave del Keystore.
 */
internal object CoberturaTestPackage {
    const val SUFFIX = ".cobertura"

    fun allows(packageName: String): Boolean = packageName.endsWith(SUFFIX)
}
