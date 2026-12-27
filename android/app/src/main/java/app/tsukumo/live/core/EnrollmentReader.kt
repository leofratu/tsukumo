package app.tsukumo.live.core

import android.os.Looper

/**
 * Lectura del registro con caché: en el hilo principal no toca el Keystore y
 * pide un refresco en segundo plano; los pedidos que llegan mientras se lee se
 * agrupan en uno. [onRefreshed] se llama al terminar una lectura buena.
 */
internal class EnrollmentReader(
    read: () -> EnrollmentSnapshot,
    private val onRefreshed: () -> Unit,
    private val canRefreshInBackground: () -> Boolean = { true },
    private val onMainThread: () -> Boolean = ::isMainThread,
) {
    /**
     * Último estado legible. La notificación y la pantalla lo usan para no
     * volver a descifrar con el Keystore en el hilo principal; se refresca
     * fuera de él cuando el registro cambia. Nunca guarda UNREADABLE: un
     * fallo de lectura no puede dejar sorda a la detección.
     */
    private val cache = EnrollmentCache(read)

    private val refreshLock = Any()
    private var refreshRunning = false
    private var refreshPending = false

    fun snapshot(): EnrollmentSnapshot {
        val current = cache.cached()
        if (current != null && current.state != CoreEnrollmentState.UNREADABLE) return current
        // Un fallo de lectura no se cachea como bueno; se vuelve a leer. La
        // detección corre fuera del hilo principal y puede hacerlo ahí mismo.
        if (onMainThread()) {
            if (canRefreshInBackground()) requestRefresh()
            return current ?: EnrollmentSnapshot.unreadable()
        }
        return refreshWithRetry()
    }

    /**
     * Relee el registro en el hilo que llama (nunca el principal, por diseño
     * de sus llamadores), reintenta si el refresco falla y deja el resultado
     * cacheado. Un fallo no borra un estado bueno que ya estaba, y si la
     * relectura falla se devuelve ese estado bueno en vez de UNREADABLE.
     */
    fun refresh(): EnrollmentSnapshot {
        val read = refreshWithRetry()
        if (read.state == CoreEnrollmentState.UNREADABLE) {
            return cache.cached() ?: read
        }
        return read
    }

    /** El registro cambió (registrar, desenrolar o revocar). */
    fun changed() {
        // El registro cambió: la caché vieja (MISSING o con el token anterior)
        // no puede tapar al nuevo. Se invalida antes de volver a leer, así una
        // relectura que falle no deja servida la caché anterior.
        cache.invalidate()
        readSucceeded()
    }

    /** La lectura salió bien: refresca la caché sin descartar el estado bueno. */
    fun readSucceeded() {
        // El aviso puede llegar desde el hilo principal (acquire/enroll).
        // El Keystore se toca siempre fuera de main.
        if (onMainThread()) {
            if (canRefreshInBackground()) requestRefresh()
        } else {
            refreshAndNotify()
        }
    }

    private fun refreshWithRetry(): EnrollmentSnapshot {
        var read = cache.refresh()
        if (read.state == CoreEnrollmentState.UNREADABLE) {
            read = cache.refresh()
        }
        return read
    }

    /**
     * Refresco fuera del hilo principal, sin tocar el Keystore en main. Al
     * terminar avisa aunque la fase no cambie, para que la pantalla y el
     * servicio vean el registro recién leído.
     */
    private fun requestRefresh() {
        synchronized(refreshLock) {
            if (refreshRunning) {
                // Un cambio que llega mientras se lee no se pierde: al
                // terminar se vuelve a leer.
                refreshPending = true
                return
            }
            refreshRunning = true
        }
        Thread({
            var again = true
            while (again) {
                refreshAndNotify()
                again = synchronized(refreshLock) {
                    if (refreshPending) {
                        refreshPending = false
                        true
                    } else {
                        refreshRunning = false
                        false
                    }
                }
            }
        }, "core-cache").apply {
            isDaemon = true
            start()
        }
    }

    private fun refreshAndNotify() {
        if (refreshWithRetry().state == CoreEnrollmentState.UNREADABLE) return
        onRefreshed()
    }

    private companion object {
        fun isMainThread(): Boolean =
            Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper()
    }
}
