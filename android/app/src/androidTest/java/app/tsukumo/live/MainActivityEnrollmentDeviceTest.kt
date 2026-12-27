package app.tsukumo.live

import android.app.Activity
import android.content.Context
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.core.PinFailure
import app.tsukumo.live.core.TokenEncryptFailed
import app.tsukumo.live.core.TokenKeyUnusable
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.security.cert.CertificateException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainActivityEnrollmentDeviceTest {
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

    private fun awaitCoreText(
        views: MainActivityViews,
        expected: String,
        message: String,
    ) {
        try {
            driver.awaitUi(message) { views.coreText.text.toString() == expected }
        } catch (error: AssertionError) {
            val actual = driver.onMain { views.coreText.text.toString() }
            throw AssertionError(
                "${error.message}; coreText='$actual' esperaba='$expected'",
                error,
            )
        }
    }

    private fun awaitThreadGone(name: String, timeoutMs: Long = 5_000L) {
        awaitCondition(
            "el hilo $name terminó",
            timeoutMs,
        ) { Thread.getAllStackTraces().keys.none { it.isAlive && it.name == name } }
    }

    @Test
    fun `enrollment fields fill from saved endpoint and keep user edits`() {
        val harness = freshCore()
        harness.store.put(TEST_URL, TEST_PIN, TEST_TOKEN)
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        driver.onMain {
            assertEquals(TEST_URL, views.enrollUrl.text.toString())
            assertEquals(TEST_PIN, views.enrollPin.text.toString())
            assertEquals("", views.enrollToken.text.toString())
            assertTrue(views.unenrollButton.isEnabled)
            assertEquals(View.GONE, views.coreAlert.visibility)
        }
        driver.onMain {
            views.enrollUrl.setText("https://otro.test:9443")
            views.enrollPin.setText("pin-editado")
        }
        driver.resume(activity)
        driver.onMain {
            assertEquals("https://otro.test:9443", views.enrollUrl.text.toString())
            assertEquals("pin-editado", views.enrollPin.text.toString())
        }
    }

    @Test
    fun `enroll saved clears token and enables unenroll`() {
        val harness = freshCore()
        harness.checkHealth = { _, _ -> }
        harness.probeEvents = { _, _, _ -> 200 }
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake, resume = false)
        val views = MainActivityViews(activity)
        driver.onMain {
            views.enrollUrl.setText(TEST_URL)
            views.enrollPin.setText(TEST_PIN)
            views.enrollToken.setText(TEST_TOKEN)
            views.enrollButton.performClick()
        }
        awaitCoreText(
            views,
            base.getString(R.string.enroll_saved, "core.test"),
            "token guardado",
        )
        driver.onMain {
            assertEquals("", views.enrollToken.text.toString())
            assertTrue(views.enrollButton.isEnabled)
            assertTrue(views.unenrollButton.isEnabled)
            assertEquals(View.GONE, views.coreAlert.visibility)
        }
        assertEquals(1, harness.store.saveCount.get())
        assertNotNull(harness.store.stored)
    }

    @Test
    fun `enroll disables buttons while working and re-enables them after`() {
        val harness = freshCore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        harness.checkHealth = { _, _ ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        harness.probeEvents = { _, _, _ -> 200 }
        val activity = driver.createActivity(FakeContext(base), resume = false)
        val views = MainActivityViews(activity)
        driver.onMain {
            views.enrollUrl.setText(TEST_URL)
            views.enrollPin.setText(TEST_PIN)
            views.enrollToken.setText(TEST_TOKEN)
            views.enrollButton.performClick()
        }
        assertTrue("La comprobación de salud no inició", entered.await(5, TimeUnit.SECONDS))
        driver.onMain {
            assertFalse(views.enrollButton.isEnabled)
            assertFalse(views.unenrollButton.isEnabled)
            assertEquals(
                base.getString(R.string.enroll_working),
                views.coreText.text.toString(),
            )
        }
        release.countDown()
        awaitCoreText(
            views,
            base.getString(R.string.enroll_saved, "core.test"),
            "token guardado",
        )
        driver.onMain {
            assertTrue(views.enrollButton.isEnabled)
            assertTrue(views.unenrollButton.isEnabled)
            assertEquals("", views.enrollToken.text.toString())
        }
    }

    @Test
    fun `enroll shows every rejection problem`() {
        val harness = freshCore()
        val activity = driver.createActivity(FakeContext(base))
        val views = MainActivityViews(activity)
        fun submit(
            url: String,
            pin: String,
            token: String,
            expected: Int,
            setup: (CoreHarness) -> Unit = {},
        ) {
            harness.checkHealth = { _, _ -> }
            harness.probeEvents = { _, _, _ -> 200 }
            harness.store.saveFailure = null
            setup(harness)
            driver.onMain {
                views.enrollUrl.setText(url)
                views.enrollPin.setText(pin)
                views.enrollToken.setText(token)
                views.enrollButton.performClick()
            }
            driver.awaitUi("mensaje ${base.getString(expected)}") {
                views.coreText.text.toString() == base.getString(expected)
            }
            driver.onMain {
                assertEquals("", views.enrollToken.text.toString())
                assertTrue(views.enrollButton.isEnabled)
                assertFalse(views.unenrollButton.isEnabled)
            }
        }
        submit("http://core.test:8443", TEST_PIN, TEST_TOKEN, R.string.enroll_bad_url)
        submit(TEST_URL, "pin-malo", TEST_TOKEN, R.string.enroll_bad_pin)
        submit(TEST_URL, TEST_PIN, "token-malo", R.string.enroll_bad_token)
        submit(TEST_URL, TEST_PIN, TEST_TOKEN, R.string.enroll_pin_mismatch) {
            it.checkHealth = { _, _ -> throw CertificateException(PinFailure.MESSAGE) }
        }
        submit(TEST_URL, TEST_PIN, TEST_TOKEN, R.string.enroll_failed) {
            it.probeEvents = { _, _, _ -> 500 }
        }
        submit(TEST_URL, TEST_PIN, TEST_TOKEN, R.string.enroll_token_rejected) {
            it.probeEvents = { _, _, _ -> 401 }
        }
        submit(TEST_URL, TEST_PIN, TEST_TOKEN, R.string.enroll_key_unusable) {
            it.store.saveFailure = TokenKeyUnusable()
        }
        submit(TEST_URL, TEST_PIN, TEST_TOKEN, R.string.enroll_storage_failed) {
            it.store.saveFailure = TokenEncryptFailed()
        }
    }

    @Test
    fun `enroll ignored its result when destroyed before the response arrives`() {
        val harness = freshCore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        harness.checkHealth = { _, _ ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        harness.probeEvents = { _, _, _ -> 200 }
        val activity = driver.createActivity(FakeContext(base))
        val views = MainActivityViews(activity)
        driver.onMain {
            views.enrollUrl.setText(TEST_URL)
            views.enrollPin.setText(TEST_PIN)
            views.enrollToken.setText(TEST_TOKEN)
            views.enrollButton.performClick()
        }
        assertTrue("La comprobación de salud no inició", entered.await(5, TimeUnit.SECONDS))
        driver.destroy(activity)
        release.countDown()
        awaitThreadGone("enroll")
        driver.onMain { }
        driver.onMain {
            assertFalse(views.enrollButton.isEnabled)
            assertEquals(TEST_TOKEN, views.enrollToken.text.toString())
            assertEquals(
                base.getString(R.string.enroll_working),
                views.coreText.text.toString(),
            )
        }
    }

    @Test
    fun `unenroll button does nothing without an enrollment`() {
        val harness = freshCore()
        val activity = driver.createActivity(FakeContext(base))
        val views = MainActivityViews(activity)
        driver.onMain {
            assertFalse(views.unenrollButton.isEnabled)
            views.unenrollButton.performClick()
        }
        assertNull(harness.store.stored)
        assertEquals(0, harness.store.deleteCount.get())
        assertFalse(activity.isDestroyed)
        driver.onMain { assertFalse(views.unenrollButton.isEnabled) }
    }

    @Test
    fun `unenroll dialog ignores double tap and cancel keeps the enrollment`() {
        val harness = freshCore()
        harness.store.put(TEST_URL, TEST_PIN, TEST_TOKEN)
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        val dialogs = DialogDriver(driver.instrumentation)
        val title = base.getString(R.string.unenroll_confirm_title)
        driver.onMain { views.unenrollButton.performClick() }
        dialogs.awaitDialog(title)
        driver.onMain { views.unenrollButton.performClick() }
        driver.instrumentation.waitForIdleSync()
        assertEquals(1, dialogs.windowsWithText(title))
        dialogs.clickButtonInDialog(title, base.getString(R.string.unenroll_confirm_cancel))
        dialogs.awaitDialogGone(title)
        assertNotNull(harness.store.stored)
        assertEquals(0, harness.store.deleteCount.get())
        driver.onMain { assertTrue(views.unenrollButton.isEnabled) }
    }

    @Test
    fun `unenroll confirm disables buttons while deleting and clears everything`() {
        val harness = freshCore()
        harness.store.put(TEST_URL, TEST_PIN, TEST_TOKEN)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        harness.store.onDelete = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        val dialogs = DialogDriver(driver.instrumentation)
        val title = base.getString(R.string.unenroll_confirm_title)
        driver.onMain {
            views.enrollToken.setText("token-temporal")
            views.unenrollButton.performClick()
        }
        dialogs.awaitDialog(title)
        dialogs.clickButtonInDialog(title, base.getString(R.string.unenroll_confirm_ok))
        try {
            assertTrue("El borrado no inició", entered.await(5, TimeUnit.SECONDS))
            driver.onMain {
                assertFalse(views.enrollButton.isEnabled)
                assertFalse(views.unenrollButton.isEnabled)
                assertEquals("", views.enrollToken.text.toString())
                views.unenrollButton.performClick()
            }
            dialogs.awaitDialogGone(title)
        } finally {
            release.countDown()
        }
        driver.awaitUi("enrolamiento borrado") {
            views.coreText.text.toString() == base.getString(R.string.unenroll_done)
        }
        dialogs.awaitDialogGone(title)
        driver.onMain {
            assertTrue(views.enrollButton.isEnabled)
            assertFalse(views.unenrollButton.isEnabled)
            assertEquals("", views.enrollToken.text.toString())
            assertEquals(View.VISIBLE, views.coreAlert.visibility)
        }
        assertNull(harness.store.stored)
        assertEquals(1, harness.store.deleteCount.get())
    }

    @Test
    fun `unenroll delete failure shows failure and keeps the button available`() {
        val harness = freshCore()
        harness.store.put(TEST_URL, TEST_PIN, TEST_TOKEN)
        harness.store.deleteFailure = IOException("disk full")
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        val dialogs = DialogDriver(driver.instrumentation)
        val title = base.getString(R.string.unenroll_confirm_title)
        driver.onMain { views.unenrollButton.performClick() }
        dialogs.awaitDialog(title)
        dialogs.clickButtonInDialog(title, base.getString(R.string.unenroll_confirm_ok))
        driver.awaitUi("fallo al desenrolar") {
            views.coreText.text.toString() == base.getString(R.string.unenroll_failed) &&
                views.enrollButton.isEnabled &&
                views.unenrollButton.isEnabled
        }
        dialogs.awaitDialogGone(title)
        driver.onMain {
            assertTrue(views.enrollButton.isEnabled)
            assertTrue(views.unenrollButton.isEnabled)
            assertEquals("", views.enrollToken.text.toString())
            assertEquals(View.GONE, views.coreAlert.visibility)
        }
        assertNotNull(harness.store.stored)
        assertEquals(0, harness.store.deleteCount.get())
    }

    @Test
    fun `destroy dismisses an open unenroll dialog`() {
        val harness = freshCore()
        harness.store.put(TEST_URL, TEST_PIN, TEST_TOKEN)
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        val dialogs = DialogDriver(driver.instrumentation)
        val title = base.getString(R.string.unenroll_confirm_title)
        driver.onMain { views.unenrollButton.performClick() }
        dialogs.awaitDialog(title)
        driver.finishReal(activity)
        dialogs.awaitDialogGone(title)
        assertTrue(activity.isDestroyed)
        assertNotNull(harness.store.stored)
    }

    @Test
    fun `unenroll ignores its result when destroyed before deletion finishes`() {
        val harness = freshCore()
        harness.store.put(TEST_URL, TEST_PIN, TEST_TOKEN)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        harness.store.onDelete = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        val dialogs = DialogDriver(driver.instrumentation)
        val title = base.getString(R.string.unenroll_confirm_title)
        driver.onMain { views.unenrollButton.performClick() }
        dialogs.awaitDialog(title)
        dialogs.clickButtonInDialog(title, base.getString(R.string.unenroll_confirm_ok))
        try {
            assertTrue("El borrado no inició", entered.await(5, TimeUnit.SECONDS))
            driver.finishReal(activity)
            assertTrue(activity.isDestroyed)
        } finally {
            release.countDown()
        }
        awaitCondition("el borrado terminó") { harness.store.stored == null }
        awaitThreadGone("unenroll")
        driver.instrumentation.waitForIdleSync()
        assertEquals(1, harness.store.deleteCount.get())
    }
}
