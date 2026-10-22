package com.fuji.xiaoji.diagnostics

import com.fuji.xiaoji.diagnostics.VoiceTraceJournal.Stage
import org.junit.Assert.*
import org.junit.Test

class VoiceTraceJournalTest {
    @Test fun lateFailureKeepsOriginalRound() {
        val lines = mutableListOf<String>()
        val journal = VoiceTraceJournal("process", { 42L }, sink = lines::add)
        val oldRound = journal.session(1)
        journal.record(oldRound, Stage.IAT, "begin")
        journal.record(journal.session(2), Stage.IAT, "begin")
        journal.record(oldRound, Stage.IAT, "stale_error", 401)
        assertTrue(lines.last().contains("trace=process/round-1 stage=IAT event=stale_error code=401"))
    }

    @Test fun restartAndInitializationHaveDistinctIdentities() {
        val first = VoiceTraceJournal("first")
        val second = VoiceTraceJournal("second")
        assertNotEquals(first.session(1), second.session(1))
        assertNotEquals(first.startup(1), first.session(1))
        assertNotEquals(first.startup(1), first.startup(2))
    }

    @Test fun boundedMemoryDoesNotDropPersistentEvents() {
        val lines = mutableListOf<String>()
        val journal = VoiceTraceJournal("p", { 1L }, capacity = 2, sink = lines::add)
        listOf(Stage.AUTH, Stage.WAKE_START, Stage.RECORDING).forEach {
            journal.record(journal.startup(1), it, "failure")
        }
        assertEquals(3, lines.size)
        assertEquals(lines.takeLast(2).joinToString("\n"), journal.snapshot())
    }

    @Test fun errorStagesRemainDistinguishable() {
        val journal = VoiceTraceJournal("p")
        listOf(Stage.AUTH, Stage.WAKE_START, Stage.RECORDING, Stage.IAT).forEach {
            journal.record(journal.startup(1), it, "failure", 10005)
        }
        assertEquals(4, journal.snapshot().lines().size)
        assertTrue(journal.snapshot().contains("stage=AUTH"))
        assertTrue(journal.snapshot().contains("stage=WAKE_START"))
        assertTrue(journal.snapshot().contains("stage=RECORDING"))
        assertTrue(journal.snapshot().contains("stage=IAT"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rawMessagesCannotBecomeDiagnosticEvents() {
        VoiceTraceJournal("p").record("p/round-1", Stage.IAT, "secret=abc user text")
    }
}
