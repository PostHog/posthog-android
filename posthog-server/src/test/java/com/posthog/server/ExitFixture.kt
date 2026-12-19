package com.posthog.server

import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Forked-JVM fixture for [PostHogExitFlushSubprocessTest]. Args: `<ingestion host> <scenario>`. */
public object ExitFixture {
    public const val MAIN_ENDED: String = "MAIN_ENDED_AT "

    @JvmStatic
    public fun main(args: Array<String>) {
        val host = args[0]
        val scenario = args[1]

        when (scenario) {
            "natural", "sigterm" -> client(host).captureThree()
            "many" -> repeat(5) { client(host).captureThree() }
            "opt-out" ->
                client(host).apply {
                    captureThree()
                    optOut()
                }
            "app-hook-closes" -> {
                val postHog = client(host)
                postHog.captureThree()
                Runtime.getRuntime().addShutdownHook(Thread { postHog.close() })
            }
            "app-hook-sets-up" ->
                Runtime.getRuntime().addShutdownHook(
                    Thread {
                        client(host).apply {
                            captureThree()
                            close()
                        }
                    },
                )
            "exit-during-close" -> {
                val postHog = client(host, maxBatchSize = 1)
                postHog.captureThree()
                thread(isDaemon = true) { postHog.close() }
                Thread.sleep(400)
                exitProcess(0)
            }
            "interrupted-close" -> interruptedClose(host, interruptedBefore = false)
            "reinterrupted-close" -> interruptedClose(host, interruptedBefore = true)
            "exit-4" -> {
                client(host).captureThree()
                exitProcess(4)
            }
            "crash" -> {
                client(host).captureThree()
                throw IllegalStateException("fixture main crash")
            }
            else -> error("unknown scenario: $scenario")
        }

        println(MAIN_ENDED + System.currentTimeMillis())
        if (scenario == "sigterm") {
            Thread.sleep(60_000)
        }
    }

    private fun interruptedClose(
        host: String,
        interruptedBefore: Boolean,
    ) {
        val postHog = client(host, maxBatchSize = 1)
        postHog.captureThree()
        val closing = CountDownLatch(1)
        val closer =
            thread {
                if (interruptedBefore) {
                    Thread.currentThread().interrupt()
                }
                closing.countDown()
                postHog.close()
            }
        closing.await()
        Thread.sleep(300)
        closer.interrupt()
        closer.join()
    }

    private fun client(
        host: String,
        maxBatchSize: Int = PostHogConfig.DEFAULT_MAX_BATCH_SIZE,
    ): PostHog =
        PostHog().apply {
            setup(
                PostHogConfig.builder("fixture_api_key")
                    .host(host)
                    .flushAt(100)
                    .maxBatchSize(maxBatchSize)
                    .flushIntervalSeconds(600)
                    .build(),
            )
        }

    private fun PostHog.captureThree() {
        repeat(3) { capture("fixture-user", "event_$it") }
    }
}
