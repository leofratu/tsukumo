package app.tsukumo.live

/**
 * Desenrolar borra token y clave: Tsukumo deja de responder hasta registrar de
 * nuevo. La confirmación solo se abre con un registro presente y nunca dos
 * veces a la vez.
 */
internal object UnenrollConfirmation {
    fun mayOpen(hasEnrollment: Boolean, showing: Boolean, working: Boolean): Boolean =
        hasEnrollment && !showing && !working
}
