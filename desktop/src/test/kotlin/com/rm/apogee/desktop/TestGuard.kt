package com.rm.apogee.desktop

import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import java.lang.management.ManagementFactory
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** The category of a test that measures time. The testAlone task runs them with nothing beside them. */
interface RunAlone

/**
 * Stops a test that hangs. Loaded by name from META-INF/services.
 *
 * A test still running after [LIMIT_SECONDS] has every thread's stack printed and is interrupted,
 * which fails it. If that doesn't end it, the process is stopped.
 */
class TestGuard : TestExecutionListener {
    private val watch = Executors.newSingleThreadScheduledExecutor { Thread(it, "test-guard").apply { isDaemon = true } }
    private var limit: Future<*>? = null

    override fun executionStarted(test: TestIdentifier) {
        if (!test.isTest) return
        val name = "${(test.source.orElse(null) as? MethodSource)?.className}.${test.displayName}"
        val thread = Thread.currentThread()
        limit = watch.schedule({ stop(name, thread) }, LIMIT_SECONDS, TimeUnit.SECONDS)
    }

    override fun executionFinished(test: TestIdentifier, result: TestExecutionResult) {
        if (!test.isTest) return
        limit?.cancel(true)
        Thread.interrupted()
    }

    private fun stop(name: String, thread: Thread) {
        System.err.println("$name still running after $LIMIT_SECONDS s")
        for (info in ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
            System.err.println("\"${info.threadName}\" ${info.threadState} ${info.lockName ?: ""}")
            for (frame in info.stackTrace) System.err.println("    at $frame")
        }
        thread.interrupt()
        // Finishing cancels this wait.
        try { Thread.sleep(GRACE_MILLIS) } catch (e: InterruptedException) { return }
        System.err.println("$name wouldn't stop, so its process is")
        System.err.flush()
        Runtime.getRuntime().halt(1)
    }

    private companion object {
        val LIMIT_SECONDS: Long = System.getProperty("apogee.testLimit")?.toLong() ?: 900
        const val GRACE_MILLIS = 20_000L
    }
}
