package com.posthog.android.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.os.Build
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import com.posthog.PostHog
import com.posthog.PostHogConfig
import com.posthog.PostHogInterface
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures `$app_action_invoked` when an agent (e.g. Gemini) or another app calls one of your
 * Android App Functions.
 *
 * Nothing is captured automatically: the platform has no hook an SDK can observe, so you add one
 * call per service or function. Both entry points are named [captureAppFunction]:
 * - the one taking an `ExecuteAppFunctionRequest`, for a service that extends the platform
 *   `android.app.appfunctions.AppFunctionService` (API 36+). Records the calling package on API 36;
 *   from API 37 the platform passes an empty one, and the interaction type is recorded instead.
 * - the one taking a function id and a block, inside an `androidx.appfunctions`
 *   `@AppFunctionDeclaration` body. The androidx service drops the calling package before your
 *   code runs, so it is never recorded on this path.
 *
 * Every event carries `$app_action_surface` = `app_function`, `$app_action_name` (the function id),
 * `$app_action_outcome` (`success`, `error` or `cancelled`), `$app_action_is_error` (`true` only for
 * `error`), `$app_action_duration_ms`, and for an error `$app_action_error_type`, such as
 * `invalid_argument`. iOS sends the same event for App Intents, so one insight
 * covers both platforms. Parameters are never captured unless you pass them in, because agents put
 * user text into them. The SDK flushes after each event, since the system may kill the process
 * once the call returns.
 */
public object PostHogAppFunctions {
    internal const val EVENT = "\$app_action_invoked"

    /**
     * Wraps the result callback of a platform `AppFunctionService.onExecuteFunction` so the call is
     * captured when you report its outcome.
     *
     * Records the function id, the calling package (API 36 only; API 37+ passes an empty one), the
     * duration (from this call to the callback),
     * whether it failed with the `AppFunctionException` error code as a label such as
     * `invalid_argument`, and on API 37+ why it was called (`$app_action_interaction_type`, such as
     * `user_query`). Your outcome is forwarded to [callback] unchanged, and only the first one is
     * captured. When the caller cancels through the `CancellationSignal`, report it with
     * `onError(AppFunctionException(ERROR_CANCELLED, ...))` so the call is recorded as `cancelled`.
     *
     * Default: no parameters are captured. Pass the values you want in [parameters]; they're sent
     * as `$app_action_parameters`.
     *
     * ```kotlin
     * override fun onExecuteFunction(
     *     request: ExecuteAppFunctionRequest,
     *     callingPackage: String,
     *     signingInfo: SigningInfo,
     *     cancellationSignal: CancellationSignal,
     *     callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
     * ) {
     *     val captured = PostHogAppFunctions.captureAppFunction(request, callingPackage, callback)
     *     captured.onResult(createTask(request))
     * }
     * ```
     *
     * @param request the request the system passed in.
     * @param callingPackage the package of the app or agent that called the function.
     * @param callback the callback the system passed in.
     * @param parameters values to record; `null` by default.
     * @param postHog the instance to capture with; the shared [PostHog] by default.
     * @return a callback to report the outcome to instead of [callback].
     */
    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    @JvmStatic
    @JvmOverloads
    public fun captureAppFunction(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
        parameters: Map<String, Any>? = null,
        postHog: PostHogInterface = PostHog,
    ): OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> {
        val startNanos = nanoTime(postHog)
        val properties =
            try {
                requestProperties(request, callingPackage, parameters)
            } catch (e: Throwable) {
                mapOf("\$app_action_name" to request.functionIdentifier)
            }

        val captured = AtomicBoolean(false)
        return object : OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> {
            override fun onResult(result: ExecuteAppFunctionResponse) {
                if (captured.compareAndSet(false, true)) captureInvocation(properties, startNanos, errorType = null, postHog)
                callback.onResult(result)
            }

            override fun onError(error: AppFunctionException) {
                if (captured.compareAndSet(false, true)) {
                    captureInvocation(properties, startNanos, errorType = errorCodeName(error.errorCode), postHog)
                }
                callback.onError(error)
            }
        }
    }

    /**
     * Runs [block] and captures `$app_action_invoked` for it, for use inside an
     * `androidx.appfunctions` `@AppFunctionDeclaration` function.
     *
     * Records [functionId] as `$app_action_name`, the duration, and whether it failed. A specific
     * `androidx.appfunctions` exception gets the platform path's label, such as `invalid_argument`
     * for `AppFunctionInvalidArgumentException`, and a cancellation `cancelled`; any other exception
     * is recorded by its class name, which minified builds obfuscate. Whatever [block] returns or throws reaches the
     * caller unchanged. Works in `suspend` functions too. The calling package is not available on
     * this path.
     *
     * Default: no parameters are captured. Pass [parameters] to record them under
     * `$app_action_parameters`.
     *
     * ```kotlin
     * @AppFunctionDeclaration
     * suspend fun createNote(title: String): Note =
     *     PostHogAppFunctions.captureAppFunction(NotesAppFunctionService.FUNCTION_ID_CREATE_NOTE) {
     *         notes.create(title)
     *     }
     * ```
     *
     * @param functionId the function's identifier, as the caller sees it: the generated
     *   `FUNCTION_ID_*` constant of your service.
     * @param parameters values to record; `null` by default.
     * @param postHog the instance to capture with; the shared [PostHog] by default.
     * @param block the function body.
     */
    @JvmSynthetic
    public inline fun <T> captureAppFunction(
        functionId: String,
        parameters: Map<String, Any>? = null,
        postHog: PostHogInterface = PostHog,
        block: () -> T,
    ): T {
        val startNanos = nanoTime(postHog)
        var error: Throwable? = null
        try {
            return block()
        } catch (e: Throwable) {
            error = e
            throw e
        } finally {
            captureTracked(functionId, parameters, startNanos, error, postHog)
        }
    }

    // Called from the inlined captureAppFunction, so its signature is part of the public ABI.
    @PublishedApi
    @JvmSynthetic
    internal fun captureTracked(
        functionId: String,
        parameters: Map<String, Any>?,
        startNanos: Long,
        error: Throwable?,
        postHog: PostHogInterface,
    ) {
        val properties = mutableMapOf<String, Any>("\$app_action_name" to functionId)
        if (!parameters.isNullOrEmpty()) properties["\$app_action_parameters"] = parameters
        captureInvocation(properties, startNanos, error?.let { errorTypeName(it) }, postHog)
    }

    // Called from the inlined captureAppFunction, so its signature is part of the public ABI.
    @PublishedApi
    @JvmSynthetic
    internal fun nanoTime(postHog: PostHogInterface): Long =
        try {
            postHog.getConfig<PostHogConfig>()?.dateProvider?.nanoTime()
        } catch (e: Throwable) {
            null
        } ?: System.nanoTime()

    internal fun captureInvocation(
        properties: Map<String, Any>,
        startNanos: Long,
        errorType: String?,
        postHog: PostHogInterface,
    ) {
        try {
            val event = properties.toMutableMap()
            event["\$app_action_surface"] = "app_function"
            val outcome =
                when (errorType) {
                    null -> "success"
                    CANCELLED -> CANCELLED
                    else -> "error"
                }
            event["\$app_action_outcome"] = outcome
            event["\$app_action_is_error"] = outcome == "error"
            event["\$app_action_duration_ms"] = (nanoTime(postHog) - startNanos) / 1_000_000
            if (outcome == "error") event["\$app_action_error_type"] = errorType!!
            postHog.capture(EVENT, properties = event)
            postHog.flush()
        } catch (e: Throwable) {
            // never let analytics break the developer's function
        }
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun requestProperties(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        parameters: Map<String, Any>?,
    ): Map<String, Any> {
        val properties = mutableMapOf<String, Any>("\$app_action_name" to request.functionIdentifier)
        // `adb shell cmd app_function` passes an empty caller
        if (callingPackage.isNotBlank()) properties["\$app_action_caller_package"] = callingPackage
        if (!parameters.isNullOrEmpty()) properties["\$app_action_parameters"] = parameters
        if (Build.VERSION.SDK_INT >= API_37) {
            runCatching {
                interactionType(
                    request,
                )?.let { properties["\$app_action_interaction_type"] = it }
            }
        }
        return properties
    }

    // TODO(compileSdk 37): call request.attribution directly.
    private fun interactionType(request: ExecuteAppFunctionRequest): String? {
        val attribution = request.javaClass.getMethod("getAttribution").invoke(request) ?: return null
        val type = attribution.javaClass.getMethod("getInteractionType").invoke(attribution) as Int
        val custom = attribution.javaClass.getMethod("getCustomInteractionType").invoke(attribution) as String?
        return custom ?: interactionTypeName(type)
    }

    internal fun interactionTypeName(type: Int): String =
        when (type) {
            1 -> "user_query"
            2 -> "user_scheduled"
            0 -> "other"
            else -> type.toString()
        }

    internal fun errorCodeName(code: Int): String =
        when (code) {
            AppFunctionException.ERROR_DENIED -> "denied"
            AppFunctionException.ERROR_INVALID_ARGUMENT -> "invalid_argument"
            AppFunctionException.ERROR_DISABLED -> "disabled"
            AppFunctionException.ERROR_FUNCTION_NOT_FOUND -> "function_not_found"
            ERROR_RESOURCE_NOT_FOUND -> "resource_not_found"
            ERROR_LIMIT_EXCEEDED -> "limit_exceeded"
            ERROR_RESOURCE_ALREADY_EXISTS -> "resource_already_exists"
            AppFunctionException.ERROR_SYSTEM_ERROR -> "system_error"
            AppFunctionException.ERROR_CANCELLED -> "cancelled"
            AppFunctionException.ERROR_APP_UNKNOWN_ERROR -> "app_unknown_error"
            ERROR_PERMISSION_REQUIRED -> "permission_required"
            ERROR_NOT_SUPPORTED -> "not_supported"
            AppFunctionException.ERROR_ENTERPRISE_POLICY_DISALLOWED -> "enterprise_policy_disallowed"
            else -> "error_$code"
        }

    // The SDK doesn't depend on androidx.appfunctions; consumer-rules.pro keeps these class names.
    internal fun errorTypeName(error: Throwable): String {
        if (error is CancellationException) return "cancelled"
        val name = error.javaClass.simpleName.ifEmpty { error.javaClass.name }
        return ANDROIDX_ERROR_TYPES[name] ?: name
    }

    private val ANDROIDX_ERROR_TYPES =
        mapOf(
            "AppFunctionDeniedException" to "denied",
            "AppFunctionInvalidArgumentException" to "invalid_argument",
            "AppFunctionDisabledException" to "disabled",
            "AppFunctionFunctionNotFoundException" to "function_not_found",
            "AppFunctionElementNotFoundException" to "resource_not_found",
            "AppFunctionLimitExceededException" to "limit_exceeded",
            "AppFunctionElementAlreadyExistsException" to "resource_already_exists",
            "AppFunctionSystemUnknownException" to "system_error",
            "AppFunctionCancelledException" to "cancelled",
            "AppFunctionAppUnknownException" to "app_unknown_error",
            "AppFunctionPermissionRequiredException" to "permission_required",
            "AppFunctionNotSupportedException" to "not_supported",
        )

    // androidx.appfunctions codes; platform AppFunctionException doesn't declare them (through API 37).
    private const val ERROR_RESOURCE_NOT_FOUND = 1500
    private const val ERROR_LIMIT_EXCEEDED = 1501
    private const val ERROR_RESOURCE_ALREADY_EXISTS = 1502
    private const val ERROR_PERMISSION_REQUIRED = 3500
    private const val ERROR_NOT_SUPPORTED = 3501
    private const val API_37 = 37
    private const val CANCELLED = "cancelled"
}
