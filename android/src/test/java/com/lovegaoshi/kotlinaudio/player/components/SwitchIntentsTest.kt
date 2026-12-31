package com.lovegaoshi.kotlinaudio.player.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitchIntentsTest {
    private var now = 10_000L
    private val intents = SwitchIntents { now }

    @Test
    fun aSongIsReplacedByTheSkipAfterItsOwn() {
        val first = intents.noteCommand()
        assertFalse("nobody skipped again", intents.supersedes(first))

        now += 140
        val second = intents.noteCommand()
        assertTrue(intents.supersedes(first))
        assertFalse(intents.supersedes(second))
    }

    @Test
    fun aSongChosenBeforeAnySkipIsReplacedByIt() {
        val chosen = intents.now()
        now += 30
        intents.noteCommand()
        assertTrue(intents.supersedes(chosen))
    }

    /** Two presses in the same millisecond are still two. */
    @Test
    fun everyCommandHasATimeOfItsOwn() {
        val first = intents.noteCommand()
        val second = intents.noteCommand()
        assertEquals(first + 1, second)
        assertTrue(intents.supersedes(first))
    }

    /** JS reads the tap as the finger lifts, the player as it lands: never earlier, and before the next. */
    @Test
    fun aTapIsAnsweredByTheTimeJsReadsAndReplacedByTheNextOne() {
        intents.noteTouch(now)
        val readByJs = now + 70
        assertFalse(intents.supersedes(readByJs))

        now += 160
        intents.noteTouch(now)
        assertTrue(intents.supersedes(readByJs))
    }

    @Test
    fun aTouchThatArrivesLateDoesNotTakeTheNewestPlace() {
        val command = intents.noteCommand()
        intents.noteTouch(command - 5)
        assertFalse(intents.supersedes(command))
    }

    /** The song that was starting is the one to hear, and a skip given meanwhile still counts. */
    @Test
    fun aFingerThatSlidOffLeavesTheSkipBeforeItInPlace() {
        val first = intents.noteCommand()
        now += 40
        intents.noteTouch(now)
        assertTrue(intents.supersedes(first))
        intents.dropTouch()
        assertFalse(intents.supersedes(first))
        assertTrue("the song of the skip before is still replaced", intents.supersedes(first - 100))

        now += 40
        intents.noteTouch(now)
        now += 40
        intents.noteCommand()
        intents.dropTouch()
        assertTrue(intents.supersedes(first))
    }

    /** The end of the queue: no other song comes. */
    @Test
    fun aSkipThatLedNowhereStopsCounting() {
        val playing = intents.noteCommand()
        now += 100
        intents.noteCommand()
        now += SwitchIntents.HOLD_MS - 1
        assertTrue(intents.supersedes(playing))
        now += 1
        assertFalse(intents.supersedes(playing))
    }

    @Test
    fun aSeekLeavesNothingOnItsWay() {
        val playing = intents.now()
        now += 20
        intents.noteTouch(now)
        intents.clear()
        assertFalse(intents.supersedes(playing))
    }
}
