package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReminderStateCodecTest {
    @Test
    fun `state survives a round trip with quotes newlines and colons in the text`() {
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "ab12cd34:1797957900",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar \"ya\"\ncon dos\nlíneas",
                    vencimiento = 1797957900,
                    triggerAtMillis = 1_700_000_060_000,
                    phase = EntryPhase.SCHEDULED,
                    dueAtMillis = 1_700_000_060_000,
                ),
                ReminderEntry(
                    ocurrencia = "sonando:6",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = 6,
                    triggerAtMillis = 1_700_000_000_000,
                    phase = EntryPhase.SOUNDING,
                    quiet = true,
                    startedAtMillis = 1_700_000_000_000,
                    postponedThrough = 1_700_001_000,
                ),
                ReminderEntry(
                    ocurrencia = "terminada:7",
                    tipo = ReminderType.ALARMA,
                    texto = "ya sonó",
                    vencimiento = 7,
                    triggerAtMillis = 1_700_000_000_000,
                    phase = EntryPhase.DONE,
                    endedAtMillis = 1_700_000_010_000,
                ),
            ),
            pendingActions = listOf(
                PendingAction(
                    key = ReminderKey("otro:5", 5),
                    type = ReminderActionType.POSPONER,
                    minutos = 10,
                    queuedAtMillis = 1_700_000_000_000,
                    attempts = 2,
                    nextAttemptAtMillis = 1_700_000_020_000,
                    targetAtMillis = 1_700_000_600_000,
                    sentAtMillis = 1_700_000_010_000,
                ),
            ),
            serverOffsetMs = 300_000L,
            actionsPaused = true,
        )
        val encoded = ReminderStateCodec.encode(state)
        assertEquals(state, ReminderStateCodec.decode(encoded))
    }

    @Test
    fun `a document with an invalid header is rejected`() {
        assertNull(ReminderStateCodec.decode("otra-version\n"))
        assertEquals(ReminderState(), ReminderStateCodec.decode("v2\nS\tno-existe"))
    }

    @Test
    fun `a corrupt line does not drop the rest of the document`() {
        val b64 = java.util.Base64.getEncoder()
            .encodeToString("uno".toByteArray())
        val decoded = ReminderStateCodec.decode(
            "v2\nE\t!!!\t5\tALARMA\t!!!\t10\tSCHEDULED\t10\t0\t0\t0\n" +
                "E\t$b64\t5\tALARMA\t$b64\t10\tSCHEDULED\t10\t0\t0\t0\nP\tbad",
        )
        assertEquals(1, decoded!!.entries.size)
        assertEquals("uno", decoded.entries.single().ocurrencia)
    }

    @Test
    fun `empty state is the default`() {
        assertEquals(ReminderState(), ReminderStateCodec.decode(""))
    }

    @Test
    fun `old v1 documents are rejected because v1 never shipped`() {
        val b64 = { s: String -> java.util.Base64.getEncoder().encodeToString(s.toByteArray()) }
        val decoded = ReminderStateCodec.decode(
            "v1\n" +
                "S\t${b64("a:100")}\t100\tALARMA\t${b64("despertar")}\t1000\t0\n" +
                "A\t${b64("b:200")}\t200\tTEMPORIZADOR\t${b64("horno")}\t0\t2000\n",
        )
        assertNull(decoded)
    }
}
