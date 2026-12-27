package app.tsukumo.live

import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class AssistantVoiceSessionDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun `session screen shows the local text and close button`() {
        var closed = 0
        var title = ""
        var body = ""
        var label = ""
        var gravity = 0
        var children = 0
        instrumentation.runOnMainSync {
            val session = AssistantVoiceSession(context) { closed += 1 }
            val root = session.onCreateContentView() as LinearLayout
            children = root.childCount
            title = (root.getChildAt(0) as TextView).text.toString()
            body = (root.getChildAt(1) as TextView).text.toString()
            gravity = root.gravity
            val button = root.getChildAt(2) as Button
            label = button.text.toString()
            button.performClick()
        }
        assertEquals(3, children)
        assertEquals(context.getString(R.string.session_title), title)
        assertEquals(context.getString(R.string.session_body), body)
        assertEquals(context.getString(R.string.session_close), label)
        assertEquals(1, closed)
        assertTrue(gravity != 0)
    }

    @Test
    fun `session show does not invoke the close action`() {
        var closed = 0
        instrumentation.runOnMainSync {
            val session = AssistantVoiceSession(context) { closed += 1 }
            session.onShow(null, 0)
            session.onShow(null, 1)
        }
        assertEquals(0, closed)
    }

    @Test
    fun `session service creates the local session`() {
        val created = AtomicReference<Any?>()
        instrumentation.runOnMainSync {
            created.set(AssistantVoiceSessionService().onNewSession(null))
        }
        assertEquals(AssistantVoiceSession::class.java, created.get()!!.javaClass)
    }
}
