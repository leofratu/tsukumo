package app.tsukumo.live

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CorruptEnrollment
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.LiveSessionStateMachine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CountDownLatch

class MainActivityLifecycleDeviceTest {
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
            runCatching { app.tsukumo.live.core.CoreLink.resetForTest() }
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

    private fun detectionLabel(value: Float): String =
        base.getString(R.string.last_detection, String.format(Locale.US, "%.2f", value))

    @Test
    fun `creation shows controls debug section and missing core alert`() {
        freshCore()
        val fake = FakeContext(base).apply {
            packageOverride = "app.tsukumo.live.no.exento"
        }
        val power = base.getSystemService(android.os.PowerManager::class.java)
        assertFalse(
            "El paquete de prueba debe estar sin exención de batería",
            power.isIgnoringBatteryOptimizations(fake.packageName),
        )
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        driver.onMain {
            assertEquals(base.getString(R.string.app_name), views.title.text.toString())
            assertEquals(base.getString(R.string.subtitle), views.subtitle.text.toString())
            assertEquals(base.getString(R.string.stopped), views.status.text.toString())
            assertEquals("0", views.count.text.toString())
            assertEquals(thresholdLabel(Settings.DEFAULT_THRESHOLD), views.thresholdText.text.toString())
            assertEquals(base.getString(R.string.start), views.startButton.text.toString())
            assertEquals(View.GONE, views.resumeView.visibility)
            assertEquals(View.GONE, views.cancelResumeButton.visibility)
            assertEquals(View.VISIBLE, views.coreAlert.visibility)
            assertEquals(
                base.getString(R.string.core_missing_notice),
                views.coreAlert.text.toString(),
            )
            assertEquals(
                base.getString(R.string.core_missing_notice),
                views.coreText.text.toString(),
            )
            assertEquals(
                base.getString(R.string.battery_pending),
                views.batteryText.text.toString(),
            )
            assertEquals(
                expectedAssistantStatusText(base, fake.packageName),
                views.assistantText.text.toString(),
            )
            assertEquals(
                base.getString(R.string.enroll_title),
                views.enrollTitle.text.toString(),
            )
            assertEquals(
                base.getString(R.string.enroll_url_hint),
                views.enrollUrl.hint.toString(),
            )
            assertEquals(
                base.getString(R.string.enroll_pin_hint),
                views.enrollPin.hint.toString(),
            )
            assertEquals(
                base.getString(R.string.enroll_token_hint),
                views.enrollToken.hint.toString(),
            )
            assertTrue(
                views.enrollToken.inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD != 0,
            )
            assertFalse(views.enrollToken.isSaveEnabled)
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, views.enrollToken.importantForAutofill)
            assertEquals(
                base.getString(R.string.enroll_button),
                views.enrollButton.text.toString(),
            )
            assertEquals(
                base.getString(R.string.unenroll_button),
                views.unenrollButton.text.toString(),
            )
            assertFalse(views.unenrollButton.isEnabled)
            assertEquals(
                base.getString(R.string.dev_webrtc_title),
                views.devTitle.text.toString(),
            )
            assertEquals(
                base.getString(R.string.dev_webrtc_toggle),
                views.devToggle.text.toString(),
            )
            assertFalse(views.devToggle.isChecked)
            assertEquals(Settings.DEFAULT_WEBRTC_STUB_URL, views.devUrl.text.toString())
            assertEquals(
                base.getString(R.string.dev_webrtc_save_url),
                views.devSaveUrl.text.toString(),
            )
            assertEquals(
                base.getString(
                    R.string.dev_webrtc_status,
                    LiveSessionStateMachine.State.IDLE.name,
                ),
                views.devStatus.text.toString(),
            )
            assertEquals(View.GONE, views.devClose.visibility)
            assertEquals(
                base.getString(R.string.dev_near_miss_toggle),
                views.devNearMiss.text.toString(),
            )
            assertTrue(views.devNearMiss.isChecked)
            assertEquals(base.getString(R.string.howto), views.howto.text.toString())
            assertEquals(Typeface.NORMAL, views.title.typeface.style)
        }
        assertTrue(fake.foregroundStarts.isEmpty())
        assertTrue(fake.serviceStarts.isEmpty())
        assertTrue(fake.permissionChecks.contains(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(fake.permissionChecks.contains(Manifest.permission.RECORD_AUDIO))
        assertEquals(
            1,
            fake.permissionChecks.count { it == Manifest.permission.POST_NOTIFICATIONS },
        )
    }

    @Test
    fun `creation requests notification permission when missing through the activity request`() {
        freshCore()
        val fake = FakeContext(base).apply { notificationsGranted = false }
        val saved = Bundle().apply {
            putBoolean("android:hasCurrentPermissionsRequest", true)
        }
        val activity = driver.createActivity(
            fake,
            savedState = saved,
            resume = false,
        )
        assertFalse(activity.isDestroyed)
        assertEquals(
            1,
            fake.permissionChecks.count { it == Manifest.permission.POST_NOTIFICATIONS },
        )
        assertTrue(fake.foregroundStarts.isEmpty())
        assertTrue(fake.serviceStarts.isEmpty())
    }

    @Test
    fun `pause before create tolerates uninitialized fields`() {
        freshCore()
        val fake = FakeContext(base)
        val activity = driver.instantiate(fake)
        driver.pause(activity)
        assertFalse(activity.isDestroyed)
        assertEquals(1, fake.unregisterCount)
        assertTrue(fake.foregroundStarts.isEmpty())
        assertTrue(fake.serviceStarts.isEmpty())
    }

    @Test
    fun `resume registers receiver and pause unregisters clears token and tolerates failure`() {
        freshCore()
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        assertEquals(1, fake.registerCount)
        val receiver = fake.registeredReceiver
        assertNotNull("No se registró el receptor de detecciones", receiver)
        val filter = fake.registeredFilter
        assertNotNull("No se registró el filtro de detecciones", filter)
        val actions = (0 until filter!!.countActions()).map { filter.getAction(it) }.toSet()
        assertEquals(
            setOf(
                WakeWordService.ACTION_DETECTED,
                WakeWordService.ACTION_STATE,
                WakeWordService.ACTION_LIVE_STATE,
            ),
            actions,
        )
        if (Build.VERSION.SDK_INT >= 33) {
            assertEquals(Context.RECEIVER_NOT_EXPORTED, fake.registeredFlags)
        } else {
            assertNull(fake.registeredFlags)
        }
        driver.onMain { views.enrollToken.setText("token-temporal") }
        driver.pause(activity)
        driver.onMain { assertEquals("", views.enrollToken.text.toString()) }
        assertEquals(1, fake.unregisterCount)
        assertNull(fake.registeredReceiver)
        fake.unregisterThrow = IllegalArgumentException("receptor no registrado")
        driver.pause(activity)
        assertEquals(2, fake.unregisterCount)
    }

    @Test
    fun `resume acquires core once and pause releases once`() {
        val harness = freshCore()
        harness.store.put(TEST_URL, TEST_PIN, TEST_TOKEN)
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        awaitCondition("CoreLink abrió un cliente") { harness.opened.get() == 1 }
        awaitCondition("El cliente abrió la fuente") { harness.sourcesOpened.get() == 1 }
        driver.resume(activity)
        assertEquals(1, harness.opened.get())
        driver.pause(activity)
        awaitCondition("La fuente se cerró al soltar CoreLink") {
            harness.sourcesClosed.get() == 1
        }
        driver.pause(activity)
        assertEquals(1, harness.sourcesClosed.get())
    }

    @Test
    fun `receiver handles detections with and without extras and refreshes state`() {
        freshCore()
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        val receiver = fake.registeredReceiver
            ?: error("No se registró el receptor de detecciones")
        val initialCount = views.count.text.toString()
        driver.onMain { receiver.onReceive(fake, null) }
        driver.onMain { receiver.onReceive(fake, Intent("app.tsukumo.live.OTRA")) }
        driver.onMain { assertEquals(initialCount, views.count.text.toString()) }
        repeat(7) { Settings.incrementCount(base) }
        driver.onMain { receiver.onReceive(fake, Intent(WakeWordService.ACTION_DETECTED)) }
        driver.onMain {
            assertEquals("7", views.count.text.toString())
            assertEquals(detectionLabel(0f), views.status.text.toString())
        }
        driver.onMain {
            receiver.onReceive(
                fake,
                Intent(WakeWordService.ACTION_DETECTED)
                    .putExtra(WakeWordService.EXTRA_COUNT, 12)
                    .putExtra(WakeWordService.EXTRA_SCORE, 0.8f),
            )
        }
        driver.onMain {
            assertEquals("12", views.count.text.toString())
            assertEquals(detectionLabel(0.8f), views.status.text.toString())
        }
        Settings.setThreshold(base, 0.75f)
        Settings.resetCount(base)
        Settings.setListeningRequested(base, true)
        driver.onMain { receiver.onReceive(fake, Intent(WakeWordService.ACTION_STATE)) }
        driver.onMain {
            assertEquals("0", views.count.text.toString())
            assertEquals(thresholdLabel(0.75f), views.thresholdText.text.toString())
            assertEquals(250, views.thresholdSeek.progress)
            assertEquals(View.VISIBLE, views.resumeView.visibility)
            assertEquals(View.VISIBLE, views.cancelResumeButton.visibility)
            assertEquals(base.getString(R.string.stopped), views.status.text.toString())
        }
        Settings.setListeningRequested(base, false)
        driver.onMain { receiver.onReceive(fake, Intent(WakeWordService.ACTION_STATE)) }
        driver.onMain {
            assertEquals(View.GONE, views.resumeView.visibility)
            assertEquals(View.GONE, views.cancelResumeButton.visibility)
        }
    }

    @Test
    fun `live state receiver updates detail close button volume stream and alert`() {
        freshCore()
        val fake = FakeContext(base).apply {
            packageOverride = "app.tsukumo.live.no.exento"
        }
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        val receiver = fake.registeredReceiver
            ?: error("No se registró el receptor de detecciones")
        val active = LiveSessionStateMachine.State.entries
            .first { it.name != LiveSessionStateMachine.State.IDLE.name }
            .name
        val idle = LiveSessionStateMachine.State.IDLE.name
        // La pantalla lee el estado de ListeningStatus; el aviso solo dice que cambió.
        fun session(detail: String? = null) =
            LiveSessionStateMachine { ListeningStatus.recordLiveState(it) }
                .also { it.tryBeginTrigger(detail) }
        val restoredStream = android.media.AudioManager.USE_DEFAULT_STREAM_TYPE
        var live = session("primer detalle")
        try {
            driver.onMain { activity.volumeControlStream = -1 }
            driver.onMain {
                receiver.onReceive(
                    fake,
                    Intent(WakeWordService.ACTION_LIVE_STATE)
                        .putExtra(WakeWordService.EXTRA_LIVE_STATE, active)
                        .putExtra(WakeWordService.EXTRA_LIVE_DETAIL, "primer detalle"),
                )
            }
            driver.onMain {
                assertEquals(
                    android.media.AudioManager.STREAM_VOICE_CALL,
                    activity.volumeControlStream,
                )
                assertEquals(
                    base.getString(R.string.dev_webrtc_status_detail, active, "primer detalle"),
                    views.devStatus.text.toString(),
                )
                assertEquals(View.VISIBLE, views.devClose.visibility)
            }
            live.resetToIdle()
            live = session("segundo detalle")
            driver.onMain {
                receiver.onReceive(
                    fake,
                    Intent(WakeWordService.ACTION_LIVE_STATE)
                        .putExtra(WakeWordService.EXTRA_LIVE_STATE, active)
                        .putExtra(WakeWordService.EXTRA_LIVE_DETAIL, "segundo detalle"),
                )
            }
            driver.onMain {
                assertEquals(
                    android.media.AudioManager.STREAM_VOICE_CALL,
                    activity.volumeControlStream,
                )
                assertEquals(
                    base.getString(R.string.dev_webrtc_status_detail, active, "segundo detalle"),
                    views.devStatus.text.toString(),
                )
            }
            live.resetToIdle()
            live = session("   ")
            driver.onMain {
                receiver.onReceive(
                    fake,
                    Intent(WakeWordService.ACTION_LIVE_STATE)
                        .putExtra(WakeWordService.EXTRA_LIVE_STATE, active)
                        .putExtra(WakeWordService.EXTRA_LIVE_DETAIL, "   "),
                )
            }
            driver.onMain {
                assertEquals(
                    base.getString(R.string.dev_webrtc_status, active),
                    views.devStatus.text.toString(),
                )
                assertEquals(View.VISIBLE, views.devClose.visibility)
            }
            Settings.setWebrtcStubEnabled(base, true)
            live.resetToIdle("fin")
            driver.onMain {
                receiver.onReceive(
                    fake,
                    Intent(WakeWordService.ACTION_LIVE_STATE)
                        .putExtra(WakeWordService.EXTRA_LIVE_STATE, idle)
                        .putExtra(WakeWordService.EXTRA_LIVE_DETAIL, "fin"),
                )
            }
            driver.onMain {
                assertEquals(restoredStream, activity.volumeControlStream)
                assertEquals(
                    base.getString(R.string.dev_webrtc_status_detail, idle, "fin"),
                    views.devStatus.text.toString(),
                )
                assertEquals(View.GONE, views.devClose.visibility)
                assertEquals(View.GONE, views.coreAlert.visibility)
            }
            session().resetToIdle()
            driver.onMain {
                receiver.onReceive(fake, Intent(WakeWordService.ACTION_LIVE_STATE))
            }
            driver.onMain {
                assertEquals(
                    base.getString(R.string.dev_webrtc_status, idle),
                    views.devStatus.text.toString(),
                )
                assertEquals(View.GONE, views.devClose.visibility)
            }
            Settings.setWebrtcStubEnabled(base, false)
            driver.onMain { receiver.onReceive(fake, Intent(WakeWordService.ACTION_STATE)) }
            driver.onMain { assertEquals(View.VISIBLE, views.coreAlert.visibility) }
            live = session()
            driver.onMain {
                activity.volumeControlStream = android.media.AudioManager.STREAM_MUSIC
                receiver.onReceive(
                    fake,
                    Intent(WakeWordService.ACTION_LIVE_STATE)
                        .putExtra(WakeWordService.EXTRA_LIVE_STATE, active),
                )
            }
            driver.onMain {
                assertEquals(
                    android.media.AudioManager.STREAM_VOICE_CALL,
                    activity.volumeControlStream,
                )
                live.resetToIdle()
                receiver.onReceive(
                    fake,
                    Intent(WakeWordService.ACTION_LIVE_STATE)
                        .putExtra(WakeWordService.EXTRA_LIVE_STATE, idle),
                )
            }
            driver.onMain {
                assertEquals(
                    android.media.AudioManager.STREAM_MUSIC,
                    activity.volumeControlStream,
                )
            }
        } finally {
            session().resetToIdle()
            Settings.setWebrtcStubEnabled(base, false)
            runCatching { driver.onMain { activity.volumeControlStream = -1 } }
        }
    }

    @Test
    fun `showCore shows every phase when another route exists`() {
        val harness = freshCore()
        harness.store.put(TEST_URL, TEST_PIN, TEST_TOKEN)
        harness.connectGate = CountDownLatch(1)
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        driver.awaitUi("Estado reconectando") {
            views.coreText.text.toString() == base.getString(R.string.enroll_reconnecting)
        }
        driver.onMain { assertEquals(View.GONE, views.coreAlert.visibility) }
        val listener = harness.listener
        assertNotNull("CoreLink no expuso el listener del stream", listener)
        harness.connectGate?.countDown()
        driver.awaitUi("Estado conectado") {
            views.coreText.text.toString() == base.getString(R.string.enroll_connected)
        }
        listener!!.onReconnecting(1_000L)
        driver.awaitUi("Estado reconectando de nuevo") {
            views.coreText.text.toString() == base.getString(R.string.enroll_reconnecting)
        }
        Settings.setWebrtcStubEnabled(base, true)
        listener.onRevoked()
        driver.awaitUi("Estado revocado") {
            views.coreText.text.toString() == base.getString(R.string.enroll_revoked)
        }
        driver.onMain { assertEquals(View.GONE, views.coreAlert.visibility) }
    }

    @Test
    fun `showCore shows idle without enrollment when debug stub is enabled`() {
        freshCore()
        Settings.setWebrtcStubEnabled(base, true)
        val activity = driver.createActivity(FakeContext(base))
        val views = MainActivityViews(activity)
        driver.onMain {
            assertEquals(
                base.getString(R.string.enroll_idle),
                views.coreText.text.toString(),
            )
            assertEquals(View.GONE, views.coreAlert.visibility)
        }
    }

    @Test
    fun `showCore shows failure when the enrollment cannot be read`() {
        val harness = freshCore()
        harness.store.loadFailure = CorruptEnrollment()
        Settings.setWebrtcStubEnabled(base, true)
        val activity = driver.createActivity(FakeContext(base))
        val views = MainActivityViews(activity)
        driver.awaitUi("Estado fallido") {
            views.coreText.text.toString() == base.getString(R.string.enroll_failed)
        }
    }

    @Test
    fun `core listener ignores phase changes after the activity is destroyed`() {
        val harness = freshCore()
        harness.store.put(TEST_URL, TEST_PIN, TEST_TOKEN)
        harness.connectGate = CountDownLatch(1)
        val activity = driver.createActivity(FakeContext(base))
        val views = MainActivityViews(activity)
        driver.awaitUi("Estado reconectando") {
            views.coreText.text.toString() == base.getString(R.string.enroll_reconnecting)
        }
        val listener = harness.listener
        assertNotNull("CoreLink no expuso el listener del stream", listener)
        driver.destroy(activity)
        val before = driver.onMain { views.coreText.text.toString() }
        listener!!.onConnected()
        driver.onMain { }
        driver.onMain {
            assertEquals(before, views.coreText.text.toString())
        }
    }
}
