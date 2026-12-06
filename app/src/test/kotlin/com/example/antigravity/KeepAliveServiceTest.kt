package com.example.antigravity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class KeepAliveServiceTest {

    @Test
    fun `T5-KA-01 executeOnExecutorSafely ignores shutdown executor without throwing RejectedExecutionException`() {
        val executor = Executors.newSingleThreadExecutor()
        val executed = AtomicInteger(0)

        assertTrue(KeepAliveService.executeOnExecutorSafely(executor) { executed.incrementAndGet() })
        executor.shutdownNow()
        assertTrue(executor.isShutdown)

        // Calling cookie flush / task removal / heartbeat after shutdown must return false cleanly, never throw
        val postShutdownResult = KeepAliveService.executeOnExecutorSafely(executor) {
            executed.incrementAndGet()
        }
        assertFalse(postShutdownResult)
    }

    @Test
    fun `T5-KA-02 heartbeatListener and isRunning state transition cleanly without exceptions`() {
        val listenerFired = AtomicBoolean(false)
        val previousListener = KeepAliveService.heartbeatListener
        val previousRunning = KeepAliveService.isRunning
        try {
            KeepAliveService.heartbeatListener = { listenerFired.set(true) }
            KeepAliveService.setRunningForTest(true)
            assertTrue(KeepAliveService.isRunning)

            KeepAliveService.heartbeatListener?.invoke()
            assertTrue(listenerFired.get())

            KeepAliveService.setRunningForTest(false)
            KeepAliveService.heartbeatListener = null
            assertFalse(KeepAliveService.isRunning)
        } finally {
            KeepAliveService.setRunningForTest(previousRunning)
            KeepAliveService.heartbeatListener = previousListener
        }
    }
}
