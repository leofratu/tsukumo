package app.tsukumo.live.webrtc

import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class SessionResultReportTest {
    private fun provisional(report: SessionReport): LiveWebRtcSession.SessionResult =
        LiveWebRtcSession.SessionResult(
            ok = true,
            sessionId = "int_1",
            detectorStopped = true,
            error = null,
            report = report.snapshot(),
        )

    @Test
    fun `el resultado lleva la copia del reporte tomada despues de la limpieza`() {
        val report = SessionReport().apply { put("started_at_ms", 1) }
        val early = provisional(report)

        // Lo que el finally escribe despues de crear el resultado.
        report.put("close_reason", ConversationCloseReason.GOODBYE.wire)
        report.put("function_call_received", 1)
        report.put("data_channel_opened", true)

        val late = report.snapshot()
        val finished = finalizeSessionResult(early, late)

        assertNotSame(early.report, late)
        assertSame(late, finished.report)
    }
}
