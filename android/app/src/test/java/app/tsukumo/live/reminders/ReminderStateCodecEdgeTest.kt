package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderStateCodecEdgeTest {
    private val entry = ReminderEntry(
        ocurrencia = "a:1",
        tipo = ReminderType.ALARMA,
        texto = "despertar",
        vencimiento = 10L,
        triggerAtMillis = 20L,
        phase = EntryPhase.SCHEDULED,
        dueAtMillis = 30L,
        quiet = true,
        startedAtMillis = 40L,
        endedAtMillis = 50L,
        postponedThrough = 60L,
    )
    private val action = PendingAction(
        key = ReminderKey("a:1", 10L),
        type = ReminderActionType.POSPONER,
        minutos = 5,
        queuedAtMillis = 70L,
        attempts = 2,
        nextAttemptAtMillis = 80L,
        targetAtMillis = 90L,
        sentAtMillis = 100L,
    )
    private val state = ReminderState(
        entries = listOf(entry),
        pendingActions = listOf(action),
        serverOffsetMs = 123L,
        actionsPaused = true,
        savedElapsedRealtimeMs = 456L,
    )

    private fun lines(): List<String> = ReminderStateCodec.encode(state).split('\n').filter { it.isNotEmpty() }

    private fun decodeVariant(index: Int, field: Int, value: String): ReminderState? {
        val copy = lines().toMutableList()
        val parts = copy[index].split('\t').toMutableList()
        parts[field] = value
        copy[index] = parts.joinToString("\t")
        return ReminderStateCodec.decode(copy.joinToString("\n"))
    }

    private fun decodeSize(index: Int, size: Int): ReminderState? {
        val copy = lines().toMutableList()
        val parts = copy[index].split('\t').toMutableList()
        while (parts.size > size) parts.removeAt(parts.lastIndex)
        while (parts.size < size) parts += ""
        copy[index] = parts.joinToString("\t")
        return ReminderStateCodec.decode(copy.joinToString("\n"))
    }

    @Test
    fun `round trip preserves every field`() {
        assertEquals(state, ReminderStateCodec.decode(ReminderStateCodec.encode(state)))
        assertEquals(ReminderState(), ReminderStateCodec.decode(""))
        assertNull(ReminderStateCodec.decode("v3\n"))
        assertNull(ReminderStateCodec.decode("not-a-header\n"))
        assertEquals(ReminderState(), ReminderStateCodec.decode("v2\n\n"))
    }

    @Test
    fun `control line tolerates short and malformed fields without throwing`() {
        val short = ReminderStateCodec.decode("v2\nC\n")
        assertNotNull(short)
        assertEquals(0L, short!!.serverOffsetMs)
        assertEquals(false, short.actionsPaused)

        val bad = ReminderStateCodec.decode("v2\nC\tbad\t1\tbad\n")
        assertNotNull(bad)
        assertEquals(0L, bad!!.serverOffsetMs)
        assertEquals(true, bad.actionsPaused)
        assertEquals(-1L, bad.savedElapsedRealtimeMs)

        val old = ReminderStateCodec.decode("v2\nC\t5\t0\n")
        assertNotNull(old)
        assertEquals(5L, old!!.serverOffsetMs)
        assertEquals(-1L, old.savedElapsedRealtimeMs)

        val unknown = ReminderStateCodec.decode("v2\nX\tfoo\n")
        assertEquals(ReminderState(), unknown)
    }

    private fun assertEntryDropped(state: ReminderState?) {
        assertNotNull(state)
        assertTrue(state!!.entries.isEmpty())
        assertEquals(listOf(action), state.pendingActions)
    }

    private fun assertActionDropped(state: ReminderState?) {
        assertNotNull(state)
        assertTrue(state!!.pendingActions.isEmpty())
        assertEquals(listOf(entry), state.entries)
    }

    @Test
    fun `the saved v2 format of today still decodes`() {
        val literal = "v2\n" +
            "C\t120\t0\t-1\n" +
            "E\tYTox\t10\tALARMA\tZGVzcGVydGFy\t20\tSCHEDULED\t30\t1\t40\t50\t60\n" +
            "P\tYTox\t10\tPOSPONER\t5\t70\t2\t80\t90\t100\n"
        val decoded = ReminderStateCodec.decode(literal)
        assertNotNull(decoded)
        assertEquals(120L, decoded!!.serverOffsetMs)
        assertEquals(false, decoded.actionsPaused)
        assertEquals(entry, decoded.entries.single())
        assertEquals(action, decoded.pendingActions.single())
    }

    @Test
    fun `every malformed entry field drops only that entry`() {
        val index = 2
        for (field in listOf(1, 2, 3, 4, 5, 6, 7, 9, 10, 11)) {
            assertEntryDropped(decodeVariant(index, field, if (field == 1 || field == 4) "A" else "x"))
        }
        assertEntryDropped(decodeSize(index, 10))
        assertEntryDropped(decodeSize(index, 13))

        val eleven = decodeSize(index, 11)
        assertNotNull(eleven)
        assertEquals(0L, eleven!!.entries.single().postponedThrough)
    }

    @Test
    fun `every malformed pending action field drops only that action`() {
        val index = 3
        for (field in listOf(1, 2, 3, 4, 5, 6, 7, 8, 9)) {
            assertActionDropped(decodeVariant(index, field, if (field == 1) "A" else "x"))
        }
        assertActionDropped(decodeSize(index, 8))
        assertActionDropped(decodeSize(index, 11))

        val nine = decodeSize(index, 9)
        assertNotNull(nine)
        assertEquals(0L, nine!!.pendingActions.single().sentAtMillis)
    }

    @Test
    fun `M12 an empty Q extra does not erase an earlier valid Q line`() {
        val ordered = state.copy(
            pendingActions = listOf(
                action.copy(hasta = 200L, expectedVencimiento = 100L),
            ),
        )
        val raw = ReminderStateCodec.encode(ordered)
        val id = java.util.Base64.getEncoder()
            .encodeToString(action.actionId.toByteArray(Charsets.UTF_8))
        val decoded = ReminderStateCodec.decode(raw + "Q\t$id\t\t\n")
        assertNotNull(decoded)
        assertEquals(ordered.pendingActions, decoded!!.pendingActions)
    }

    @Test
    fun `O2 a Q line with non positive fields is ignored`() {
        val id = java.util.Base64.getEncoder()
            .encodeToString(action.actionId.toByteArray(Charsets.UTF_8))
        for ((hasta, expected) in listOf(
            "-5" to "",
            "0" to "",
            "" to "0",
            "" to "-2",
            "-1" to "-2",
        )) {
            val raw = ReminderStateCodec.encode(state) +
                "Q\t$id\t$hasta\t$expected\n"
            val decoded = ReminderStateCodec.decode(raw)
            assertNotNull(decoded)
            assertNull("hasta=$hasta expected=$expected", decoded!!.pendingActions.single().hasta)
            assertNull(
                "hasta=$hasta expected=$expected",
                decoded.pendingActions.single().expectedVencimiento,
            )
        }
    }

    @Test
    fun `L lines carry the timestamp and malformed ones are ignored`() {
        val listed = state.copy(
            listedSounding = setOf("a", "b:2"),
            listedSoundingAtMillis = 123_456L,
        )
        val decoded = ReminderStateCodec.decode(ReminderStateCodec.encode(listed))!!
        assertEquals(setOf("a", "b:2"), decoded.listedSounding)
        assertEquals(123_456L, decoded.listedSoundingAtMillis)

        val b64 = java.util.Base64.getEncoder()
            .encodeToString("x".toByteArray(Charsets.UTF_8))
        for (line in listOf(
            "L\t$b64",
            "L\tx\t$b64",
            "L\t0\t$b64",
            "L\t-5\t$b64",
            "L\t10",
            "L\t10\t$b64\textra",
        )) {
            val bad = ReminderStateCodec.decode("v2\n$line\n")!!
            assertTrue("line=$line", bad.listedSounding.isEmpty())
            assertEquals("line=$line", 0L, bad.listedSoundingAtMillis)
        }
    }

    @Test
    fun `a corrupt line does not discard the entries around it`() {
        val raw = lines().toMutableList().also { it.add(2, "E\tbad") }.joinToString("\n")
        val decoded = ReminderStateCodec.decode(raw)
        assertNotNull(decoded)
        assertEquals(listOf(entry), decoded!!.entries)
        assertEquals(listOf(action), decoded.pendingActions)
        assertTrue(decoded.actionsPaused)
    }
}
