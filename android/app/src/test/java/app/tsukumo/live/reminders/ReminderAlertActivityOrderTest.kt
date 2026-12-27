package app.tsukumo.live.reminders

import android.content.Context
import android.content.Intent
import org.junit.After
import org.junit.Test
import org.mockito.Mockito

class ReminderAlertActivityOrderTest {
    @After
    fun tearDown() {
        ReminderAlertBridge.resetForTest()
    }

    /** El motor termina de cargar justo después de la primera consulta de la pantalla. */
    private class LoadingHost(private var loaded: Boolean) : ReminderAlertBridge.Host {
        private val alert = ActiveAlert(
            key = ReminderKey("o1", 1L),
            tipo = ReminderType.values().first(),
            texto = "texto",
            quiet = false,
            startedAtMillis = 0L,
        )

        private fun <T> query(answer: (Boolean) -> T): T = answer(loaded).also { loaded = true }

        override fun isReady(context: Context): Boolean = query { it }
        override fun alerts(context: Context): List<ActiveAlert> = query { if (it) listOf(alert) else emptyList() }
        override fun requestState(context: Context) = Unit
        override fun action(context: Context, key: ReminderKey, type: ReminderActionType) = Unit
    }

    private fun refreshedWith(host: ReminderAlertBridge.Host): ReminderAlertActivity {
        ReminderAlertBridge.host = host
        val activity = Mockito.spy(ReminderAlertActivity())
        Mockito.doReturn("texto").`when`(activity).getString(Mockito.anyInt())
        ReminderAlertActivityAccess.newIntent(activity, Mockito.mock(Intent::class.java))
        return activity
    }

    @Test
    fun `a load that finishes during the refresh does not close the alert screen`() {
        val activity = refreshedWith(LoadingHost(loaded = false))
        Mockito.verify(activity, Mockito.never()).finish()
    }

    @Test
    fun `a ready runtime without alerts closes the alert screen`() {
        val host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = true
            override fun alerts(context: Context): List<ActiveAlert> = emptyList()
            override fun requestState(context: Context) = Unit
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) = Unit
        }
        Mockito.verify(refreshedWith(host)).finish()
    }
}
