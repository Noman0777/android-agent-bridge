package dev.brantley.agentbridge.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceStateTest {
    private val t0 = 1_000_000L

    @Test
    fun fullLoopReturnsToListening() {
        var s = VoiceState()
        s = reduce(s, VoiceEvent.Start, t0)
        assertEquals(VoicePhase.LISTENING, s.phase)
        s = reduce(s, VoiceEvent.WakeHeard, t0 + 100)
        assertEquals(VoicePhase.COMMAND, s.phase)
        assertEquals(1, s.wakeCount)
        s = reduce(s, VoiceEvent.CommandPartial("you"), t0 + 200)
        assertEquals("you", s.partialTranscript)
        s = reduce(s, VoiceEvent.CommandFinal("youtube kholo"), t0 + 300)
        assertEquals(VoicePhase.VERIFYING, s.phase)
        assertEquals("youtube kholo", s.transcript)
        s = reduce(s, VoiceEvent.VerifyPassed, t0 + 400)
        assertEquals(VoicePhase.EXECUTING, s.phase)
        assertEquals(1, s.commandCount)
        s = reduce(s, VoiceEvent.Executed, t0 + 500)
        assertEquals(VoicePhase.RESPONDING, s.phase)
        s = reduce(s, VoiceEvent.Responded, t0 + 600)
        assertEquals(VoicePhase.LISTENING, s.phase)
        assertEquals("", s.transcript)
    }

    @Test
    fun verifyFailedReturnsToListeningSilently() {
        var s = reduce(VoiceState(), VoiceEvent.Start, t0)
        s = reduce(s, VoiceEvent.WakeHeard, t0 + 100)
        s = reduce(s, VoiceEvent.CommandFinal("youtube kholo"), t0 + 200)
        assertEquals(VoicePhase.VERIFYING, s.phase)
        s = reduce(s, VoiceEvent.VerifyFailed, t0 + 300)
        assertEquals(VoicePhase.LISTENING, s.phase)
        assertEquals(1, s.wakeCount)
        assertEquals(0, s.commandCount)
        assertEquals("", s.transcript)
    }

    @Test
    fun verifyUncertainAsksForRepeat() {
        var s = reduce(VoiceState(), VoiceEvent.Start, t0)
        s = reduce(s, VoiceEvent.WakeHeard, t0 + 100)
        s = reduce(s, VoiceEvent.CommandFinal("youtube kholo"), t0 + 200)
        s = reduce(s, VoiceEvent.VerifyUncertain, t0 + 300)
        assertEquals(VoicePhase.RESPONDING, s.phase)
        assertTrue(s.notice?.contains("say it again") == true)
        s = reduce(s, VoiceEvent.Responded, t0 + 400)
        assertEquals(VoicePhase.LISTENING, s.phase)
        assertNull(s.notice)
    }

    @Test
    fun verifyTimeoutIgnoresStaleCommand() {
        var s = reduce(VoiceState(), VoiceEvent.Start, t0)
        s = reduce(s, VoiceEvent.WakeHeard, t0)
        s = reduce(s, VoiceEvent.CommandFinal("youtube kholo"), t0 + 100)
        s = reduce(s, VoiceEvent.Tick(t0 + 100 + VoiceTimeouts.VERIFY_MS + 1), t0)
        assertEquals(VoicePhase.LISTENING, s.phase)
        // A late VerifyPassed must not execute the stale command.
        s = reduce(s, VoiceEvent.VerifyPassed, t0 + 100 + VoiceTimeouts.VERIFY_MS + 2)
        assertEquals(VoicePhase.LISTENING, s.phase)
        assertEquals(0, s.commandCount)
    }

    @Test
    fun commandTimeoutReturnsToListening() {
        var s = reduce(VoiceState(), VoiceEvent.Start, t0)
        s = reduce(s, VoiceEvent.WakeHeard, t0)
        assertEquals(VoicePhase.COMMAND, s.phase)
        s = reduce(s, VoiceEvent.Tick(t0 + VoiceTimeouts.COMMAND_MS + 1), t0)
        assertEquals(VoicePhase.LISTENING, s.phase)
    }

    @Test
    fun respondTimeoutReturnsToListening() {
        var s = reduce(VoiceState(), VoiceEvent.Start, t0)
        s = reduce(s, VoiceEvent.WakeHeard, t0)
        s = reduce(s, VoiceEvent.CommandFinal("youtube kholo"), t0 + 100)
        s = reduce(s, VoiceEvent.VerifyPassed, t0 + 200)
        s = reduce(s, VoiceEvent.Executed, t0 + 300)
        assertEquals(VoicePhase.RESPONDING, s.phase)
        s = reduce(s, VoiceEvent.Tick(t0 + 300 + VoiceTimeouts.RESPOND_MS + 1), t0)
        assertEquals(VoicePhase.LISTENING, s.phase)
    }

    @Test
    fun cancelAbandonsCommand() {
        var s = reduce(VoiceState(), VoiceEvent.Start, t0)
        s = reduce(s, VoiceEvent.WakeHeard, t0)
        s = reduce(s, VoiceEvent.CommandPartial("you"), t0 + 100)
        s = reduce(s, VoiceEvent.Cancel, t0 + 200)
        assertEquals(VoicePhase.LISTENING, s.phase)
        assertEquals("", s.partialTranscript)
    }

    @Test
    fun engineErrorFallsBackToListeningAndKeepsMessage() {
        var s = reduce(VoiceState(), VoiceEvent.Start, t0)
        s = reduce(s, VoiceEvent.WakeHeard, t0)
        s = reduce(s, VoiceEvent.EngineError("mic busy"), t0 + 100)
        assertEquals(VoicePhase.LISTENING, s.phase)
        assertEquals("mic busy", s.error)
    }

    @Test
    fun outOfOrderEventsAreIgnored() {
        var s = reduce(VoiceState(), VoiceEvent.Start, t0)
        // No wake yet: VerifyPassed and CommandFinal must not move the phase.
        s = reduce(s, VoiceEvent.VerifyPassed, t0 + 100)
        assertEquals(VoicePhase.LISTENING, s.phase)
        s = reduce(s, VoiceEvent.CommandFinal("youtube kholo"), t0 + 200)
        assertEquals(VoicePhase.LISTENING, s.phase)
        assertEquals(0, s.commandCount)
        // A second Start is a no-op.
        s = reduce(s, VoiceEvent.Start, t0 + 300)
        assertEquals(VoicePhase.LISTENING, s.phase)
    }

    @Test
    fun stopResetsToIdleButKeepsCounts() {
        var s = reduce(VoiceState(), VoiceEvent.Start, t0)
        s = reduce(s, VoiceEvent.WakeHeard, t0 + 100)
        s = reduce(s, VoiceEvent.Stop, t0 + 200)
        assertEquals(VoicePhase.IDLE, s.phase)
        assertEquals(1, s.wakeCount)
        assertNull(s.error)
        assertTrue(s.phaseStartedAtMs == 0L)
    }
}
