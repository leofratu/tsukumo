package app.tsukumo.live

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.LiveSessionStateMachine
import app.tsukumo.live.webrtc.StubUrlPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

class MainActivityControlsDeviceTest {
    private lateinit var base: Context
    private lateinit var driver: ActivityDriver
    private lateinit var prefs: Map<String, *>
    private var core: CoreHarness? = null

    @Before
    fun setUp() {
        base = InstrumentationRegistry.getInstrumentation().targetContext
        driver = ActivityDriver()
        prefs = TestPrefs.snapshot(base)
        TestPrefs.defaults(base)
    }

    @After
    fun tearDown() {
        try {
            driver.cleanup()
        } finally {
            runCatching { core?.releaseAndReset() }
            core = null
            runCatching { TestPrefs.restore(base, prefs) }
        }
        assertFalse("WakeWordService no debe quedar en marcha", ListeningStatus.isRunning)
    }

    private fun freshCore(): CoreHarness {
        core?.releaseAndReset()
        return CoreHarness(base).also { core = it }
    }

    private fun thresholdLabel(value: Float): String =
        base.getString(R.string.threshold_label, String.format(Locale.US, "%.2f", value))

    @Test
    fun `start button with microphone permission starts intercepted service`() {
        freshCore()
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        fake.permissionChecks.clear()
        driver.onMain { views.startButton.performClick() }
        assertEquals(1, fake.foregroundStarts.size)
        val intent = fake.foregroundStarts.single()
        assertEquals(
            ComponentName(base.packageName, WakeWordService::class.java.name),
            intent.component,
        )
        assertTrue(fake.serviceStarts.isEmpty())
        assertTrue(fake.permissionChecks.contains(Manifest.permission.RECORD_AUDIO))
        assertTrue(fake.permissionChecks.contains(Manifest.permission.POST_NOTIFICATIONS))
        driver.onMain {
            assertEquals(base.getString(R.string.starting), views.status.text.toString())
            assertEquals(base.getString(R.string.stop), views.startButton.text.toString())
        }
        assertFalse(ListeningStatus.isRunning)
    }

    @Test
    fun `start button without microphone permission asks for it and does not start`() {
        freshCore()
        val fake = FakeContext(base).apply { micGranted = false }
        val saved = Bundle().apply {
            putBoolean("android:hasCurrentPermissionsRequest", true)
        }
        val activity = driver.createActivity(fake, savedState = saved)
        val views = MainActivityViews(activity)
        fake.permissionChecks.clear()
        driver.onMain { views.startButton.performClick() }
        assertTrue(fake.foregroundStarts.isEmpty())
        assertTrue(fake.serviceStarts.isEmpty())
        assertEquals(
            2,
            fake.permissionChecks.count { it == Manifest.permission.RECORD_AUDIO },
        )
        driver.onMain {
            assertEquals(base.getString(R.string.need_mic), views.status.text.toString())
            assertEquals(base.getString(R.string.start), views.startButton.text.toString())
        }
    }

    @Test
    fun `start button with microphone permission and missing notifications keeps start running`() {
        freshCore()
        val fake = FakeContext(base).apply { notificationsGranted = false }
        val saved = Bundle().apply {
            putBoolean("android:hasCurrentPermissionsRequest", true)
        }
        val activity = driver.createActivity(fake, savedState = saved)
        val views = MainActivityViews(activity)
        fake.permissionChecks.clear()
        driver.onMain { views.startButton.performClick() }
        assertTrue(fake.permissionChecks.contains(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(fake.permissionChecks.contains(Manifest.permission.RECORD_AUDIO))
        assertEquals(1, fake.foregroundStarts.size)
        driver.onMain {
            assertEquals(base.getString(R.string.starting), views.status.text.toString())
            assertEquals(base.getString(R.string.stop), views.startButton.text.toString())
        }
    }

    @Test
    fun `permission result callback refreshes only for the microphone request code`() {
        freshCore()
        val fake = FakeContext(base).apply { micGranted = true }
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        for (code in listOf(101, 999)) {
            fake.permissionChecks.clear()
            driver.onMain {
                activity.onRequestPermissionsResult(
                    code,
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                    intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED),
                )
                assertEquals(base.getString(R.string.stopped), views.status.text.toString())
            }
            assertTrue(
                "El código $code no debe refrescar",
                fake.permissionChecks.isEmpty(),
            )
        }
        fake.micGranted = false
        fake.permissionChecks.clear()
        driver.onMain {
            activity.onRequestPermissionsResult(
                100,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED),
            )
        }
        assertTrue(fake.permissionChecks.contains(Manifest.permission.RECORD_AUDIO))
        driver.onMain {
            assertEquals(base.getString(R.string.need_mic), views.status.text.toString())
        }
        fake.micGranted = true
        fake.permissionChecks.clear()
        driver.onMain {
            activity.onRequestPermissionsResult(
                100,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED),
            )
        }
        assertTrue(fake.permissionChecks.contains(Manifest.permission.RECORD_AUDIO))
        driver.onMain {
            assertEquals(base.getString(R.string.stopped), views.status.text.toString())
        }
    }

    @Test
    fun `no reanudar cancels the pending request and stops the service`() {
        freshCore()
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        Settings.setListeningRequested(base, true)
        val receiver = fake.registeredReceiver ?: error("Sin receptor")
        driver.onMain { receiver.onReceive(fake, Intent(WakeWordService.ACTION_STATE)) }
        driver.onMain {
            assertEquals(View.VISIBLE, views.resumeView.visibility)
            assertEquals(View.VISIBLE, views.cancelResumeButton.visibility)
        }
        driver.onMain { views.cancelResumeButton.performClick() }
        assertFalse(Settings.listeningRequested(base))
        assertEquals(1, fake.serviceStarts.size)
        val stopIntent = fake.serviceStarts.single()
        assertEquals(WakeWordService.ACTION_STOP, stopIntent.action)
        assertEquals(
            ComponentName(base.packageName, WakeWordService::class.java.name),
            stopIntent.component,
        )
        driver.onMain {
            assertEquals(View.GONE, views.resumeView.visibility)
            assertEquals(View.GONE, views.cancelResumeButton.visibility)
            assertEquals(base.getString(R.string.stopped), views.status.text.toString())
        }
    }

    @Test
    fun `reset counter clears the stored count`() {
        freshCore()
        repeat(3) { Settings.incrementCount(base) }
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        driver.onMain { assertEquals("3", views.count.text.toString()) }
        driver.onMain { views.resetButton.performClick() }
        assertEquals(0, Settings.count(base))
        driver.onMain { assertEquals("0", views.count.text.toString()) }
    }

    @Test
    fun `threshold moves by code and user and clamps the seek bar`() {
        freshCore()
        Settings.setThreshold(base, 0.99f)
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        driver.onMain {
            assertEquals(thresholdLabel(0.99f), views.thresholdText.text.toString())
            assertEquals(490, views.thresholdSeek.progress)
        }
        Settings.setThreshold(base, 0.05f)
        val receiver = fake.registeredReceiver ?: error("Sin receptor")
        driver.onMain { receiver.onReceive(fake, Intent(WakeWordService.ACTION_STATE)) }
        driver.onMain {
            assertEquals(thresholdLabel(0.05f), views.thresholdText.text.toString())
            assertEquals(0, views.thresholdSeek.progress)
        }
        Settings.setThreshold(base, 0.75f)
        driver.onMain { receiver.onReceive(fake, Intent(WakeWordService.ACTION_STATE)) }
        driver.onMain {
            assertEquals(thresholdLabel(0.75f), views.thresholdText.text.toString())
            assertEquals(250, views.thresholdSeek.progress)
        }
        Settings.prefs(base).edit().putFloat(Settings.KEY_THRESHOLD, 1.5f).commit()
        driver.onMain { receiver.onReceive(fake, Intent(WakeWordService.ACTION_STATE)) }
        driver.onMain {
            assertEquals(thresholdLabel(1.5f), views.thresholdText.text.toString())
            assertEquals(499, views.thresholdSeek.progress)
        }
        Settings.setThreshold(base, 0.99f)
        driver.onMain { receiver.onReceive(fake, Intent(WakeWordService.ACTION_STATE)) }
        driver.onMain {
            views.thresholdSeek.setProgress(200)
            assertEquals(thresholdLabel(0.99f), views.thresholdText.text.toString())
        }
        assertEquals(0.99f, Settings.threshold(base), 0.0001f)
        driver.onMain {
            val seek = views.thresholdSeek
            seek.measure(
                View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(50, View.MeasureSpec.AT_MOST),
            )
            seek.layout(0, 0, 500, 50)
            val down = SystemClock.uptimeMillis()
            val eventDown = MotionEvent.obtain(
                down,
                down,
                MotionEvent.ACTION_DOWN,
                100f,
                25f,
                0,
            )
            val eventMove = MotionEvent.obtain(
                down,
                down + 10,
                MotionEvent.ACTION_MOVE,
                400f,
                25f,
                0,
            )
            val eventUp = MotionEvent.obtain(
                down,
                down + 20,
                MotionEvent.ACTION_UP,
                400f,
                25f,
                0,
            )
            seek.onTouchEvent(eventDown)
            seek.onTouchEvent(eventMove)
            seek.onTouchEvent(eventUp)
            eventDown.recycle()
            eventMove.recycle()
            eventUp.recycle()
        }
        val finalProgress = driver.onMain { views.thresholdSeek.progress }
        val expected = (finalProgress + 500) / 1000f
        assertEquals(expected, Settings.threshold(base), 0.001f)
        driver.onMain {
            assertEquals(thresholdLabel(expected), views.thresholdText.text.toString())
        }
    }

    @Test
    fun `dev section toggles settings updates alert saves url and closes live session`() {
        freshCore()
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        driver.onMain {
            assertEquals(View.VISIBLE, views.coreAlert.visibility)
            views.devToggle.performClick()
            assertTrue(views.devToggle.isChecked)
        }
        assertTrue(Settings.webrtcStubEnabled(base))
        driver.onMain { assertEquals(View.GONE, views.coreAlert.visibility) }
        driver.onMain {
            views.devToggle.performClick()
            assertFalse(views.devToggle.isChecked)
        }
        assertFalse(Settings.webrtcStubEnabled(base))
        driver.onMain { assertEquals(View.VISIBLE, views.coreAlert.visibility) }
        driver.onMain {
            views.devNearMiss.performClick()
            assertFalse(views.devNearMiss.isChecked)
        }
        assertFalse(Settings.nearMissClipsEnabled(base))
        driver.onMain {
            views.devNearMiss.performClick()
            assertTrue(views.devNearMiss.isChecked)
        }
        assertTrue(Settings.nearMissClipsEnabled(base))
        driver.onMain {
            assertFalse(views.recordingToggle.isChecked)
            views.recordingToggle.performClick()
        }
        assertTrue(Settings.recordingEnabled(base))
        driver.onMain { views.recordingToggle.performClick() }
        assertFalse(Settings.recordingEnabled(base))
        driver.onMain {
            views.devUrl.setText("http://127.0.0.1:8765/ ")
            views.devSaveUrl.performClick()
        }
        assertEquals("http://127.0.0.1:8765", Settings.webrtcStubUrl(base))
        driver.onMain {
            assertEquals("http://127.0.0.1:8765", views.devUrl.text.toString())
            assertEquals(
                base.getString(R.string.dev_webrtc_url_saved, "http://127.0.0.1:8765"),
                views.devStatus.text.toString(),
            )
        }
        val invalid = "http://example.com"
        val invalidMessage = runCatching {
            StubUrlPolicy.normalize(invalid) { id, args ->
                if (args.isEmpty()) base.getString(id) else base.getString(id, *args)
            }
        }
            .exceptionOrNull()?.message
            ?: error("StubUrlPolicy debía rechazar la URL pública")
        driver.onMain {
            views.devUrl.setText(invalid)
            views.devSaveUrl.performClick()
        }
        assertEquals("http://127.0.0.1:8765", Settings.webrtcStubUrl(base))
        driver.onMain { assertEquals(invalidMessage, views.devStatus.text.toString()) }
        val active = LiveSessionStateMachine.State.entries
            .first { it.name != LiveSessionStateMachine.State.IDLE.name }
            .name
        val receiver = fake.registeredReceiver ?: error("Sin receptor")
        // La pantalla lee el estado de ListeningStatus; el aviso solo dice que cambió.
        val session = LiveSessionStateMachine { ListeningStatus.recordLiveState(it) }
        try {
            session.tryBeginTrigger()
            driver.onMain {
                receiver.onReceive(
                    fake,
                    Intent(WakeWordService.ACTION_LIVE_STATE)
                        .putExtra(WakeWordService.EXTRA_LIVE_STATE, active),
                )
            }
            driver.onMain {
                assertEquals(View.VISIBLE, views.devClose.visibility)
                views.devClose.performClick()
            }
        } finally {
            session.resetToIdle()
        }
        assertEquals(1, fake.serviceStarts.size)
        val closeIntent = fake.serviceStarts.single()
        assertEquals(WakeWordService.ACTION_CLOSE_LIVE, closeIntent.action)
        assertEquals(
            ComponentName(base.packageName, WakeWordService::class.java.name),
            closeIntent.component,
        )
    }
}
