package com.doublesymmetry.trackplayer.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AudioDeviceRegistrationTest {
    @Test fun destructionDuringRegistrationCleansUpAfterBinderReturns() = runBlocking {
        val caller = Thread.currentThread()
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val events = mutableListOf<String>()
        val job = watchAudioDevices(
            register = {
                assertNotSame(caller, Thread.currentThread())
                entered.countDown()
                check(unblock.await(3, TimeUnit.SECONDS))
                events.add("registered")
            },
            unregister = {
                assertNotSame(caller, Thread.currentThread())
                events.add("removed")
            },
            onFailure = { throw it }
        )
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            job.cancel()
            job.cancel()
            assertTrue(events.isEmpty())
        } finally {
            unblock.countDown()
        }
        withTimeout(3000) { job.join() }
        assertEquals(listOf("registered", "removed"), events)
    }

    @Test fun partialRegistrationAndCleanupFailuresDoNotCancelService() = runBlocking {
        val failures = mutableListOf<String?>()
        val job = watchAudioDevices(
            register = { error("register") },
            unregister = { error("remove") },
            onFailure = { failures.add(it.message) }
        )
        withTimeout(3000) { job.join() }
        assertEquals(listOf("register", "remove"), failures)
    }
}
