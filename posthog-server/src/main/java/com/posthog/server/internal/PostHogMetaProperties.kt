package com.posthog.server.internal

import com.posthog.internal.PostHogLogger
import com.posthog.server.PostHog
import java.io.StringReader
import java.net.URL
import java.util.Properties

internal const val POSTHOG_META_PROPERTIES_FILE = "posthog-meta.properties"
internal const val POSTHOG_MAP_ID_PROPERTY = "io.posthog.proguard.mapid"
internal const val POSTHOG_RELEASE_ID_PROPERTY = "io.posthog.release.id"

// hog writes UUIDs, which have 36 characters. Every stack frame carries the map id, so a long value
// from a damaged or hand-written file would make each exception event much larger. A shortened id
// would not match the upload, so a longer value is ignored instead.
private const val MAX_ID_LENGTH = 256

/** The ids the build wrote into [POSTHOG_META_PROPERTIES_FILE]. Either can be null. */
internal data class PostHogBuildMeta(
    val mapId: String?,
    val releaseId: String?,
)

/**
 * Reads the ids that the build wrote into [POSTHOG_META_PROPERTIES_FILE]. Exception frames carry
 * the map id, so PostHog finds the build's symbols (a ProGuard mapping or a source bundle).
 * Every event carries the release id as `$release_id`, so PostHog reports the release the build
 * belongs to. `hog error-tracking process --kind jvm --meta-out` (hog 1.1.0 or newer) writes the
 * file into the application's resources, also when the PostHog Maven or Gradle plugin runs it.
 *
 * The context class loader comes first because application servers load each application with
 * its own loader, and the SDK's loader may be a shared parent that cannot see the file. Both ids
 * come from the first file that holds either of them, so they always describe the same build.
 * A file with other ids further down the classpath usually comes from a library that applied a
 * PostHog build plugin, so it is logged. Returns null when no loader has such a file. Never throws.
 */
internal fun loadBuildMetaFromClasspath(
    logger: PostHogLogger,
    classLoaders: List<ClassLoader?>? = null,
): PostHogBuildMeta? {
    // Keyed by location, because a child loader also lists the files of its parent.
    val found = linkedMapOf<String, PostHogBuildMeta>()
    for (classLoader in (classLoaders ?: defaultClassLoaders(logger)).filterNotNull().distinct()) {
        try {
            for (url in classLoader.getResources(POSTHOG_META_PROPERTIES_FILE)) {
                val location = url.toString()
                if (location !in found) {
                    readBuildMeta(url, logger)?.let { found[location] = it }
                }
            }
        } catch (e: Throwable) {
            logger.log("Failed reading $POSTHOG_META_PROPERTIES_FILE: $e.")
        }
    }

    val (location, meta) =
        found.entries.firstOrNull() ?: run {
            logger.log(
                "No $POSTHOG_MAP_ID_PROPERTY or $POSTHOG_RELEASE_ID_PROPERTY in $POSTHOG_META_PROPERTIES_FILE on the " +
                    "classpath, so exception frames carry no map_id and events carry no \$release_id.",
            )
            return null
        }
    val others = found.filterValues { it != meta }.keys
    if (others.isNotEmpty()) {
        logger.log(
            "Using the ids in $location and ignoring other ids in ${others.joinToString()}. A library " +
                "that ships its own $POSTHOG_META_PROPERTIES_FILE can give exceptions the wrong ids, so " +
                "apply the PostHog build plugin only in the application module.",
        )
    }
    meta.mapId?.let { logger.log("releaseIdentifier found in $location: $it") }
    meta.releaseId?.let { logger.log("\$release_id found in $location: $it") }
    return meta
}

/**
 * The context class loader, then the SDK's own. With a SecurityManager installed, reading the
 * context class loader needs the getClassLoader permission, so a refusal leaves that loader out
 * instead of failing setup.
 */
private fun defaultClassLoaders(logger: PostHogLogger): List<ClassLoader?> {
    val contextClassLoader =
        try {
            Thread.currentThread().contextClassLoader
        } catch (e: Throwable) {
            logger.log("Not reading $POSTHOG_META_PROPERTIES_FILE through the context class loader: $e.")
            null
        }
    return listOf(contextClassLoader, PostHog::class.java.classLoader)
}

private fun readBuildMeta(
    url: URL,
    logger: PostHogLogger,
): PostHogBuildMeta? =
    try {
        // Without caches, so that reading a file inside a jar does not keep the jar open.
        url.openConnection().apply { useCaches = false }.getInputStream().use { stream ->
            // Properties.load would read a UTF-8 byte order mark, which some Windows editors write,
            // as part of the first key, and so lose that key's id.
            val text = stream.readBytes().toString(Charsets.UTF_8).removePrefix("\uFEFF")
            val properties = Properties().apply { load(StringReader(text)) }
            PostHogBuildMeta(
                mapId = properties.id(POSTHOG_MAP_ID_PROPERTY, url, logger),
                releaseId = properties.id(POSTHOG_RELEASE_ID_PROPERTY, url, logger),
            ).takeIf { it.mapId != null || it.releaseId != null }
        }
    } catch (e: Throwable) {
        logger.log("Failed reading $url: $e.")
        null
    }

private fun Properties.id(
    key: String,
    url: URL,
    logger: PostHogLogger,
): String? {
    val value = getProperty(key)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (value.length > MAX_ID_LENGTH) {
        logger.log("Ignoring $key in $url, because it has ${value.length} characters and an id has at most $MAX_ID_LENGTH.")
        return null
    }
    return value
}
