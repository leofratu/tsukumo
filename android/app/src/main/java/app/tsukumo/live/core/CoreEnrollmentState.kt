package app.tsukumo.live.core

/**
 * Estado del registro de la tablet en Core.
 *
 * [MISSING], [REVOKED] y [UNREADABLE] no sirven para abrir una sesión: sin
 * registro utilizable la tablet tiene que avisar en vez de callarse.
 */
enum class CoreEnrollmentState {
    ENROLLED,
    MISSING,
    REVOKED,
    UNREADABLE,
    ;

    val usable: Boolean get() = this == ENROLLED
}

/**
 * Hay que avisar y sonar NACK solo cuando no hay registro utilizable y
 * tampoco otra ruta configurada (el stub de depuración).
 */
fun coreNeedsEnrollment(
    state: CoreEnrollmentState,
    debugBuild: Boolean,
    stubSettingEnabled: Boolean,
): Boolean = !state.usable && !(debugBuild && stubSettingEnabled)
