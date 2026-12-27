package app.tsukumo.live.core

import app.tsukumo.live.webrtc.LiveSignalingRoute
import app.tsukumo.live.webrtc.decideLiveRoute
import java.net.URL
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreEnrollmentStateTest {
    private val cipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES"))

    private val pin = "sha256/" + "A".repeat(43) + "="

    private val token = "ab".repeat(32)

    @Test
    fun `missing enrollment with no other route is a missing enrollment`() {
        val store = store()
        assertEquals(CoreEnrollmentState.MISSING, store.state())
        assertMissing(LiveSignalingRoute.LOCAL, store.state(), debugBuild = false, stub = false)
        assertMissing(LiveSignalingRoute.LOCAL, store.state(), debugBuild = true, stub = false)
    }

    @Test
    fun `an enrolled tablet routes through core`() {
        val store = store()
        store.save(URL("https://127.0.0.1:8443"), pin, token)
        assertEquals(CoreEnrollmentState.ENROLLED, store.state())
        val decision = decideLiveRoute(store.state(), debugBuild = false, stubSettingEnabled = false)
        assertEquals(LiveSignalingRoute.CORE, decision.route)
        assertFalse(decision.missingEnrollment)
    }

    @Test
    fun `revoked and unreadable enrollments count as missing until the stub is on`() {
        val revoked = store()
        revoked.save(URL("https://127.0.0.1:8443"), pin, token)
        revoked.markRevoked()
        assertEquals(CoreEnrollmentState.REVOKED, revoked.state())
        assertMissing(LiveSignalingRoute.LOCAL, revoked.state(), debugBuild = false, stub = false)

        val directory = Files.createTempDirectory("core-unreadable").toFile()
        val unreadable = EnrollmentStore(directory, cipher)
        directory.resolve(EnrollmentStore.FILE_NAME).writeText("basura\n")
        assertEquals(CoreEnrollmentState.UNREADABLE, unreadable.state())
        assertMissing(LiveSignalingRoute.LOCAL, unreadable.state(), debugBuild = true, stub = false)
    }

    @Test
    fun `the warning needs no usable enrollment and no debug stub`() {
        assertFalse(coreNeedsEnrollment(CoreEnrollmentState.ENROLLED, false, false))
        assertTrue(coreNeedsEnrollment(CoreEnrollmentState.MISSING, false, false))
        assertTrue(coreNeedsEnrollment(CoreEnrollmentState.REVOKED, false, false))
        assertTrue(coreNeedsEnrollment(CoreEnrollmentState.UNREADABLE, false, false))
        assertFalse(coreNeedsEnrollment(CoreEnrollmentState.MISSING, true, true))
        assertTrue(coreNeedsEnrollment(CoreEnrollmentState.MISSING, false, true))
    }

    @Test
    fun `a debug stub is another route and silences the warning`() {
        val state = CoreEnrollmentState.MISSING
        val stub = decideLiveRoute(state, debugBuild = true, stubSettingEnabled = true)
        assertEquals(LiveSignalingRoute.STUB, stub.route)
        assertFalse(stub.missingEnrollment)

        val release = decideLiveRoute(state, debugBuild = false, stubSettingEnabled = true)
        assertEquals(LiveSignalingRoute.LOCAL, release.route)
        assertTrue(release.missingEnrollment)
    }

    @Test
    fun `enrollment warning also checks the debug build without the stub`() {
        assertTrue(coreNeedsEnrollment(CoreEnrollmentState.MISSING, true, false))
        assertFalse(coreNeedsEnrollment(CoreEnrollmentState.ENROLLED, true, true))
    }

    @Test
    fun `enrollment state usability is true only when enrolled`() {
        for (state in CoreEnrollmentState.entries) {
            assertEquals(state == CoreEnrollmentState.ENROLLED, state.usable)
        }
        assertTrue(CoreEnrollmentState.ENROLLED.usable)
        assertFalse(CoreEnrollmentState.MISSING.usable)
        assertFalse(CoreEnrollmentState.REVOKED.usable)
        assertFalse(CoreEnrollmentState.UNREADABLE.usable)
        assertFalse(coreNeedsEnrollment(CoreEnrollmentState.MISSING, debugBuild = true, stubSettingEnabled = true))
        assertTrue(coreNeedsEnrollment(CoreEnrollmentState.REVOKED, debugBuild = false, stubSettingEnabled = true))
        assertTrue(coreNeedsEnrollment(CoreEnrollmentState.UNREADABLE, debugBuild = false, stubSettingEnabled = false))
    }

    private fun assertMissing(
        route: LiveSignalingRoute,
        state: CoreEnrollmentState,
        debugBuild: Boolean,
        stub: Boolean,
    ) {
        val decision = decideLiveRoute(state, debugBuild, stub)
        assertEquals(route, decision.route)
        assertTrue("state=$state debug=$debugBuild stub=$stub", decision.missingEnrollment)
    }

    private fun store(): EnrollmentStore {
        val directory = Files.createTempDirectory("core-state").toFile()
        return EnrollmentStore(directory, cipher)
    }
}
