package com.posthog.android.sample.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.Build
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import com.posthog.PostHog
import com.posthog.android.appfunctions.captureAppFunction

/** Platform path: implements the framework service directly, so the calling package is visible. */
@RequiresApi(Build.VERSION_CODES.BAKLAVA)
class EchoPlatformAppFunctionService : AppFunctionService() {
    override fun onExecuteFunction(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        signingInfo: SigningInfo,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
    ) {
        val message = request.parameters.getPropertyString("message")
        val tracked =
            PostHog.captureAppFunction(
                request,
                callingPackage,
                callback,
                parameters = message?.let { mapOf("message" to it) },
            )
        if (request.functionIdentifier != "platformEcho" || message == null || message == "fail") {
            tracked.onError(AppFunctionException(AppFunctionException.ERROR_INVALID_ARGUMENT, "rejected"))
            return
        }
        val result =
            GenericDocument.Builder<GenericDocument.Builder<*>>("", "", "")
                .setPropertyString(ExecuteAppFunctionResponse.PROPERTY_RETURN_VALUE, "echo: $message")
                .build()
        tracked.onResult(ExecuteAppFunctionResponse(result))
    }
}
