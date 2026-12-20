package com.posthog.server

import com.posthog.internal.PostHogThreadFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Shared cache provider for local-evaluation feature flag definitions.
 *
 * With local evaluation enabled, instances without a personal API key only read
 * [getFlagDefinitions]. They do not call [shouldFetchFlagDefinitions] or publish definitions.
 *
 * Implementations usually coordinate fetch leadership across instances with a personal API key.
 * When [shouldFetchFlagDefinitions] returns true, this instance fetches definitions from
 * PostHog and receives them through [onFlagDefinitionsReceived]. When it returns
 * false, this instance reads definitions from [getFlagDefinitions] instead.
 *
 * Provider methods return [CompletionStage] so implementations can use either blocking
 * backends or async clients such as Reactor `Mono.toFuture()`; `Flux` should be reduced
 * to one result first, for example with `next()` or `collectList()`. The SDK waits for
 * these stages in its current synchronous flag-loading flow, for up to 10 seconds per call.
 *
 * Provider errors are handled defensively by the SDK and logged as warnings, also when debug
 * logging is off. Failed or timed-out calls and malformed cached data never clear definitions
 * that are already loaded. Failed reads fall back to the API only when no definitions are
 * loaded yet and a personal API key is configured. A failed fetch decision fetches from the API.
 * Failed writes and shutdowns do not fail flag evaluation or SDK shutdown. A failed write also
 * makes the next fetch unconditional, so the SDK retries the write with a full set of definitions.
 */
public interface PostHogFlagDefinitionCacheProvider {
    /**
     * Return cached flag definitions, or null when the cache is empty or unavailable.
     *
     * The data should use the shared local-evaluation definitions shape returned by PostHog's
     * `/flags/definitions` endpoint: `flags`, `group_type_mapping`, `cohorts`,
     * `minimal_flag_called_events`, and `property_matching_version`. Preserve the matching version
     * with the definitions; older entries without it use legacy property matching. Data without a
     * `flags` list, or with a flag whose `key` is missing, blank or not a string, or that has no
     * `filters`, is ignored as malformed. Only a JSON boolean `true` enables `minimal_flag_called_events`.
     */
    public fun getFlagDefinitions(): CompletionStage<Map<String, Any?>?>

    /**
     * Return true when this SDK instance should fetch definitions from PostHog.
     * Called only when a personal API key is configured.
     */
    public fun shouldFetchFlagDefinitions(): CompletionStage<Boolean>

    /**
     * Called with flag definitions after this SDK instance successfully fetches fresh definitions from PostHog.
     *
     * Implementations are responsible for serializing and storing this data in their cache backend.
     */
    public fun onFlagDefinitionsReceived(data: Map<String, Any?>): CompletionStage<Void?>

    /**
     * Clean up any resources held by the provider, such as distributed locks.
     */
    public fun shutdown(): CompletionStage<Void?>
}

/**
 * Blocking convenience base class for [PostHogFlagDefinitionCacheProvider].
 *
 * Extend this when your cache backend is synchronous. Async implementations should
 * implement [PostHogFlagDefinitionCacheProvider] directly and return their own
 * [CompletionStage] values.
 *
 * The blocking methods run one at a time, in order, on a daemon thread owned by this provider,
 * so the SDK's provider timeout applies to them. When a call times out, the SDK interrupts it.
 * A call that ignores the interrupt keeps the thread busy, and later calls fail right away until
 * it returns, so a stuck backend can't start more threads, make every later call wait for the
 * full timeout, or let an older write finish after a newer one. [shutdownBlocking] runs on a
 * separate thread so it still runs while a call is stuck.
 * The threads end after a minute idle and never keep the JVM from exiting.
 */
public abstract class PostHogBlockingFlagDefinitionCacheProvider : PostHogFlagDefinitionCacheProvider {
    private val executor = singleThreadExecutor("PostHogFlagDefinitionCacheProvider")
    private val shutdownExecutor = singleThreadExecutor("PostHogFlagDefinitionCacheProviderShutdown")

    // The call running on [executor], or null when it is idle.
    @Volatile
    private var runningCall: CompletableFuture<*>? = null

    /**
     * Return cached flag definitions, or null when the cache is empty or unavailable.
     */
    public abstract fun getFlagDefinitionsBlocking(): Map<String, Any?>?

    /**
     * Return true when this SDK instance should fetch definitions from PostHog.
     * Called only when a personal API key is configured.
     */
    public abstract fun shouldFetchFlagDefinitionsBlocking(): Boolean

    /**
     * Store freshly fetched definitions in the backing cache.
     */
    public abstract fun onFlagDefinitionsReceivedBlocking(data: Map<String, Any?>): Unit

    /**
     * Clean up any resources held by the provider, such as distributed locks.
     */
    public open fun shutdownBlocking() {
    }

    public final override fun getFlagDefinitions(): CompletionStage<Map<String, Any?>?> = runBlocking { getFlagDefinitionsBlocking() }

    public final override fun shouldFetchFlagDefinitions(): CompletionStage<Boolean> = runBlocking { shouldFetchFlagDefinitionsBlocking() }

    public final override fun onFlagDefinitionsReceived(data: Map<String, Any?>): CompletionStage<Void?> =
        runBlocking {
            onFlagDefinitionsReceivedBlocking(data)
            null
        }

    public final override fun shutdown(): CompletionStage<Void?> =
        runBlocking(shutdownExecutor) {
            shutdownBlocking()
            null
        }

    private fun <T> runBlocking(
        executor: ThreadPoolExecutor = this.executor,
        call: () -> T,
    ): CompletionStage<T> {
        val result = InterruptibleFuture<T>(executor)
        val tracksRunningCall = executor === this.executor
        if (tracksRunningCall && runningCall?.isCancelled == true) {
            result.completeExceptionally(
                IllegalStateException("An earlier flag definition cache call is still running after it was cancelled"),
            )
            return result
        }
        val worker =
            executor.submit {
                if (tracksRunningCall) runningCall = result
                try {
                    result.complete(call())
                } catch (e: Throwable) {
                    result.completeExceptionally(e)
                } finally {
                    if (tracksRunningCall) runningCall = null
                }
            }
        result.setWorker(worker)
        return result
    }

    // CompletableFuture.cancel does not interrupt the thread running the call, so this forwards it,
    // and purges the executor so a cancelled call still in the queue is dropped right away.
    private class InterruptibleFuture<T>(
        private val executor: ThreadPoolExecutor,
    ) : CompletableFuture<T>() {
        @Volatile
        private var worker: Future<*>? = null

        @Volatile
        private var interruptOnCancel = false

        fun setWorker(worker: Future<*>) {
            this.worker = worker
            if (isCancelled) {
                worker.cancel(interruptOnCancel)
                executor.purge()
            }
        }

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            interruptOnCancel = mayInterruptIfRunning
            val cancelled = super.cancel(mayInterruptIfRunning)
            if (cancelled) {
                worker?.cancel(mayInterruptIfRunning)
                executor.purge()
            }
            return cancelled
        }
    }

    private companion object {
        private const val IDLE_THREAD_KEEP_ALIVE_SECONDS: Long = 60

        private fun singleThreadExecutor(name: String): ThreadPoolExecutor =
            ThreadPoolExecutor(
                1,
                1,
                IDLE_THREAD_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
                PostHogThreadFactory(name),
            ).apply { allowCoreThreadTimeOut(true) }
    }
}
