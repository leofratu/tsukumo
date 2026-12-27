package app.tsukumo.live.core

import android.content.Context
import java.net.URL
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

class CoreLinkTest {
    private val context: Context = mock(Context::class.java)

    @After
    fun tearDown() {
        CoreLink.resetForTest()
        awaitQuiet()
    }

    @Test
    fun `release without a machine does nothing`() {
        CoreLink.resetForTest()
        CoreLink.release()
        assertEquals(CorePhase.IDLE, CoreLink.phase)
    }

    @Test
    fun `listeners observe phase changes and stale or throwing listeners are isolated`() {
        val store = EnrollmentStore(dir(), cipher)
        store.save(base, pin, token)
        val seen = mutableListOf<CorePhase>()
        val seen2 = mutableListOf<CorePhase>()
        val live = mutableListOf<SseEvent>()
        var listener: LiveEventsClient.Listener? = null
        val coordinator = CoreLink.installForTest(
            store = store,
            openClient = { _, opened ->
                listener = opened
                parkedClient(opened)
            },
        )
        try {
            coordinator.acquire()
            val throwing: (CorePhase) -> Unit = { throw IllegalStateException("listener") }
            val throwingLive: (SseEvent) -> Unit = { throw IllegalStateException("live") }
            CoreLink.addListener(throwing)
            CoreLink.addListener { seen += it }
            val removed: (CorePhase) -> Unit = { seen2 += it }
            CoreLink.addListener(removed)
            CoreLink.removeListener(removed)
            CoreLink.addLiveEventListener(throwingLive)
            CoreLink.addLiveEventListener { live += it }
            val removedLive: (SseEvent) -> Unit = { live += it }
            CoreLink.addLiveEventListener(removedLive)
            CoreLink.removeLiveEventListener(removedLive)

            listener!!.onConnected()
            assertEquals(listOf(CorePhase.CONNECTED), seen)
            assertTrue(seen2.isEmpty())
            listener!!.onEvent(SseEvent("probe", "x"))
            assertEquals(listOf(SseEvent("probe", "x")), live)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `context entry points use the installed coordinator`() {
        val store = EnrollmentStore(dir(), cipher)
        store.save(base, pin, token)
        val coordinator = CoreLink.installForTest(
            store = store,
            openClient = { _, opened -> parkedClient(opened) },
        )
        try {
            assertEquals(token, CoreLink.activeEnrollment(context)?.token)
            assertEquals(base.toString(), CoreLink.savedEndpoint(context)?.baseUrl)
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentState(context))
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentSnapshot(context).state)
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.refreshEnrollmentSnapshot(context).state)
            CoreLink.acquire(context)
            CoreLink.release()
            CoreLink.markRevoked(context, "cd".repeat(32))
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentState(context))
            CoreLink.revokeCurrent(context)
            assertEquals(CoreEnrollmentState.REVOKED, CoreLink.enrollmentState(context))
            assertTrue(CoreLink.unenroll(context))
            assertNull(CoreLink.savedEndpoint(context))
            assertNull(CoreLink.activeEnrollment(context))
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `enroll through the installed coordinator saves or rejects`() {
        val store = EnrollmentStore(dir(), cipher)
        val coordinator = CoreLink.installForTest(
            store = store,
            checkHealth = { _, _ -> },
            probeEvents = { _, _, _ -> 200 },
        )
        try {
            assertTrue(CoreLink.enroll(context, base.toString(), pin, token) is EnrollResult.Saved)
            assertEquals(token, CoreLink.activeEnrollment(context)?.token)
            val rejected = CoreLink.enroll(context, "not-a-url", pin, token)
            assertEquals(EnrollResult.Rejected(EnrollProblem.URL), rejected)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a failed unenroll reports failure and publishes FAILED`() {
        val store = EnrollmentStore(dir(), cipher)
        val coordinator = CoreLink.installForTest(
            store = store,
            erase = { throw java.io.IOException("disk") },
        )
        val phases = mutableListOf<CorePhase>()
        CoreLink.addListener { phases += it }
        try {
            assertTrue(!CoreLink.unenroll(context))
            assertEquals(CorePhase.FAILED, CoreLink.phase)
            assertTrue(phases.isNotEmpty())
            assertTrue(phases.all { it == CorePhase.FAILED })
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `an enrollment change invalidates and notifies listeners`() {
        val store = ToggleStore(dir())
        store.save(base, pin, token)
        val coordinator = CoreLink.installForTest(store = store)
        val phases = mutableListOf<CorePhase>()
        CoreLink.addListener { phases += it }
        try {
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentSnapshot(context).state)
            store.save(base, pin, "cd".repeat(32))
            CoreLink.enrollmentChangedForTest()
            assertEquals("cd".repeat(32), CoreLink.enrollmentSnapshot(context).enrollment?.token)
            assertNotNull(phases)
            assertEquals(1, phases.size)
        } finally {
            coordinator.release()
        }
    }
}
