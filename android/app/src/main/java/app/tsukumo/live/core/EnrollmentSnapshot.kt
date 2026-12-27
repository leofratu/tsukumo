package app.tsukumo.live.core

/**
 * Estado y registro del enrolamiento leídos en una sola operación.
 *
 * El registro no es nulo exactamente cuando el estado es [CoreEnrollmentState.ENROLLED],
 * así que una ruta que exige Core nunca recibe un estado enrolado sin registro.
 * Leer ambos por separado dejaba esa ventana: entre dos lecturas otro hilo podía
 * revocar o borrar el registro, o el Keystore podía fallar la segunda vez.
 */
data class EnrollmentSnapshot(
    val state: CoreEnrollmentState,
    val enrollment: StoredEnrollment?,
) {
    init {
        require((state == CoreEnrollmentState.ENROLLED) == (enrollment != null)) {
            "estado y registro no concuerdan: state=$state enrollment=${enrollment != null}"
        }
    }

    companion object {
        fun from(loaded: StoredEnrollment?): EnrollmentSnapshot = when {
            loaded == null -> EnrollmentSnapshot(CoreEnrollmentState.MISSING, null)
            loaded.revoked || loaded.token.isEmpty() ->
                EnrollmentSnapshot(CoreEnrollmentState.REVOKED, null)
            else -> EnrollmentSnapshot(CoreEnrollmentState.ENROLLED, loaded)
        }

        fun unreadable(): EnrollmentSnapshot =
            EnrollmentSnapshot(CoreEnrollmentState.UNREADABLE, null)
    }
}
