package com.posthog.android

import org.gradle.api.logging.Logger
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import java.util.concurrent.ConcurrentHashMap

/** Logs each warning once per build, however many upload tasks run into it. */
internal abstract class PostHogBuildWarnings : BuildService<BuildServiceParameters.None> {
    private val logged = ConcurrentHashMap.newKeySet<String>()

    fun warnOnce(
        logger: Logger,
        message: String,
    ) {
        if (logged.add(message)) {
            logger.warn(message)
        }
    }
}
