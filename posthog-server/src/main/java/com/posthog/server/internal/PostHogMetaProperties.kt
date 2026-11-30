package com.posthog.server.internal

import com.posthog.internal.PostHogLogger
import com.posthog.server.PostHog
import java.util.Properties

internal const val POSTHOG_META_PROPERTIES_FILE = "posthog-meta.properties"
internal const val POSTHOG_MAP_ID_PROPERTY = "io.posthog.proguard.mapid"
internal const val POSTHOG_RELEASE_ID_PROPERTY = "io.posthog.release.id"

/** The ids the build wrote into [POSTHOG_META_PROPERTIES_FILE]. Either can be null. */
internal data class PostHogBuildMeta(
    val mapId: String?,
    val releaseId: String?,
)

/**
 * Reads the ids that the build wrote into [POSTHOG_META_PROPERTIES_FILE]. Exception frames carry
 * the map id, so PostHog finds the build's symbols (a ProGuard mapping or a source bundle).
 * Exception events carry the release id as `$release_id`, so PostHog reports the release the build
 * belongs to. The posthog-maven-plugin, the `com.posthog.jvm` Gradle plugin, or
 * `posthog-cli jvm upload --meta-out` writes the file into the application's resources.
 *
 * The context class loader comes first because application servers load each application with
 * its own loader, and the SDK's loader may be a shared parent that cannot see the file. Both ids
 * come from the first file that holds either of them, so they always describe the same build.
 * Returns null when no loader has such a file. Never throws.
 */
internal fun loadBuildMetaFromClasspath(
    logger: PostHogLogger,
    classLoaders: List<ClassLoader?> =
        listOf(Thread.currentThread().contextClassLoader, PostHog::class.java.classLoader),
): PostHogBuildMeta? {
    for (classLoader in classLoaders.filterNotNull().distinct()) {
        val meta =
            try {
                classLoader.getResourceAsStream(POSTHOG_META_PROPERTIES_FILE)?.use { stream ->
                    val properties = Properties().apply { load(stream) }
                    PostHogBuildMeta(
                        mapId = properties.nonBlank(POSTHOG_MAP_ID_PROPERTY),
                        releaseId = properties.nonBlank(POSTHOG_RELEASE_ID_PROPERTY),
                    )
                }
            } catch (e: Throwable) {
                logger.log("Failed reading $POSTHOG_META_PROPERTIES_FILE: $e.")
                null
            }
        if (meta != null && (meta.mapId != null || meta.releaseId != null)) {
            meta.mapId?.let { logger.log("releaseIdentifier found in $POSTHOG_META_PROPERTIES_FILE: $it") }
            meta.releaseId?.let { logger.log("\$release_id found in $POSTHOG_META_PROPERTIES_FILE: $it") }
            return meta
        }
    }

    logger.log(
        "No $POSTHOG_MAP_ID_PROPERTY or $POSTHOG_RELEASE_ID_PROPERTY in $POSTHOG_META_PROPERTIES_FILE on the " +
            "classpath, so exceptions carry no map_id and no \$release_id.",
    )
    return null
}

private fun Properties.nonBlank(key: String): String? = getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }
