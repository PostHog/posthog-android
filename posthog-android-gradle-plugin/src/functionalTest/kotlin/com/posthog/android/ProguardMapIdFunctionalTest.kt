package com.posthog.android

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Properties
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Pins that the proguard map id is the hash of the mapping file the build
 * finally produces. On AGP 9.4+ with core library desugaring, R8 writes an
 * intermediate mapping that a later task merges into `mapping.txt`.
 */
internal class ProguardMapIdFunctionalTest {
    @get:Rule
    val projectDir = TemporaryFolder()

    companion object {
        private const val AGP_VERSION = "9.4.1"
        private const val MAP_ID_PROPERTY = "io.posthog.proguard.mapid"
        private const val PG_MAP_HASH_PREFIX = "# pg_map_hash: SHA-256 "
        private const val GENERATE_TASK = ":app:postHogGenerateMapIdTaskRelease"
        private const val NOT_DEOBFUSCATED = "crashes from this build could not be deobfuscated"

        private val pluginClasspath: String by lazy {
            val metadata =
                ProguardMapIdFunctionalTest::class.java.classLoader
                    .getResource("plugin-under-test-metadata.properties")
                    ?: error("plugin-under-test-metadata.properties not on the test classpath")
            val properties = metadata.openStream().use { Properties().apply { load(it) } }
            properties
                .getProperty("implementation-classpath")
                .split(File.pathSeparator)
                .joinToString(", ") { "'${it.replace("\\", "\\\\")}'" }
        }
    }

    private val fakeCliLog: File get() = File(projectDir.root, "fake-cli-args.txt")

    private fun setUpProject(
        desugaring: Boolean,
        extraAppScript: String = "",
    ) {
        val fakeCli = File(projectDir.root, "fake-bin/hog")
        fakeCli.parentFile.mkdirs()
        fakeCli.writeText("#!/bin/sh\necho \"$@\" >> ${fakeCliLog.absolutePath}\nexit 0\n")
        fakeCli.setExecutable(true)

        File(projectDir.root, "settings.gradle").writeText(
            """
            dependencyResolutionManagement {
                repositories {
                    google()
                    mavenCentral()
                }
            }
            include ':app'
            """.trimIndent(),
        )
        File(projectDir.root, "build.gradle").writeText(
            """
            buildscript {
                repositories {
                    google()
                    mavenCentral()
                }
                dependencies {
                    classpath 'com.android.tools.build:gradle:$AGP_VERSION'
                    classpath files($pluginClasspath)
                }
            }
            """.trimIndent(),
        )
        File(projectDir.root, "gradle.properties").writeText("android.useAndroidX=true\n")
        System.getenv("ANDROID_HOME")?.let {
            File(projectDir.root, "local.properties").writeText("sdk.dir=$it\n")
        }

        val app = File(projectDir.root, "app").apply { mkdirs() }
        File(app, "src/main").mkdirs()
        File(app, "src/main/AndroidManifest.xml").writeText("<manifest />")
        writeSource(methodName = "today")
        File(app, "proguard-rules.pro").writeText("-keep,allowobfuscation class com.posthog.test.** { *; }\n")

        val desugaringOptions =
            if (desugaring) {
                """
                |    compileOptions {
                |        coreLibraryDesugaringEnabled true
                |    }
                """.trimMargin()
            } else {
                ""
            }
        val desugaringDependency =
            if (desugaring) {
                "dependencies {\n    coreLibraryDesugaring 'com.android.tools:desugar_jdk_libs:2.1.5'\n}"
            } else {
                ""
            }

        File(app, "build.gradle").writeText(
            """
            |apply plugin: 'com.android.application'
            |apply plugin: 'com.posthog.android'
            |
            |android {
            |    namespace 'com.posthog.test'
            |    compileSdk 36
            |    defaultConfig {
            |        minSdk 23
            |        versionCode 1
            |        versionName '1.0'
            |    }
            |$desugaringOptions
            |    buildTypes {
            |        release {
            |            minifyEnabled true
            |            proguardFiles 'proguard-rules.pro'
            |        }
            |    }
            |}
            |
            |$desugaringDependency
            |
            |tasks.withType(com.posthog.android.PostHogCliExecTask).configureEach {
            |    postHogExecutable = '${fakeCli.absolutePath}'
            |}
            |$extraAppScript
            """.trimMargin(),
        )
    }

    // java.time below minSdk 26 is what pulls the desugared library into R8.
    private fun writeSource(methodName: String) {
        val dir = File(projectDir.root, "app/src/main/java/com/posthog/test").apply { mkdirs() }
        File(dir, "Placeholder.java").writeText(
            """
            package com.posthog.test;

            import java.time.LocalDate;

            public class Placeholder {
                public static String $methodName() {
                    return LocalDate.now().plusDays(1).toString();
                }
            }
            """.trimIndent(),
        )
    }

    private fun runner(vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDir.root)
            .withArguments(*arguments)

    private fun expectedMapIdFromFinalMapping(): String {
        val mapping = File(projectDir.root, "app/build/outputs/mapping/release/mapping.txt")
        val hash =
            mapping.useLines { lines ->
                lines.take(20).firstOrNull { it.startsWith(PG_MAP_HASH_PREFIX) }?.removePrefix(PG_MAP_HASH_PREFIX)
            } ?: error("no pg_map_hash in ${mapping.absolutePath}")
        return UUID.nameUUIDFromBytes(hash.toByteArray()).toString()
    }

    private fun packagedMapId(): String? {
        val apk = File(projectDir.root, "app/build/outputs/apk/release/app-release-unsigned.apk")
        return ZipFile(apk).use { zip ->
            val entry = zip.getEntry("assets/posthog-meta.properties") ?: error("no posthog-meta.properties in $apk")
            zip.getInputStream(entry).use { Properties().apply { load(it) } }.getProperty(MAP_ID_PROPERTY)
        }
    }

    private fun assembleAndAssertMapIdMatchesFinalMapping(): String {
        fakeCliLog.delete()
        val result = runner(":app:assembleRelease", "--stacktrace").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(GENERATE_TASK)?.outcome)

        val expected = expectedMapIdFromFinalMapping()
        assertEquals(expected, packagedMapId(), "map id packaged in the APK")
        val cliArgs = fakeCliLog.readText()
        assertTrue(cliArgs.contains("--map-id $expected "), "hog args: $cliArgs")
        return expected
    }

    @Test
    fun `map id follows the final mapping with core library desugaring across rebuilds`() {
        setUpProject(desugaring = true)

        val first = assembleAndAssertMapIdMatchesFinalMapping()
        writeSource(methodName = "tomorrow")
        val second = assembleAndAssertMapIdMatchesFinalMapping()

        assertNotEquals(first, second)
    }

    @Test
    fun `an unusable mapping file fails the map id task`() {
        val emptyMapping = File(projectDir.root, "empty-mapping.txt").apply { createNewFile() }
        val missingMapping = File(projectDir.root, "missing-mapping.txt")
        val cases =
            listOf(
                Triple("empty", "files('${emptyMapping.absolutePath}')", emptyMapping.absolutePath),
                Triple("missing", "files('${missingMapping.absolutePath}')", missingMapping.absolutePath),
                Triple("none", "files()", null),
            )

        for ((name, mappingFiles, expectedPath) in cases) {
            // doFirst, so the override wins over the plugin's own wiring whatever the configure order.
            setUpProject(
                desugaring = false,
                extraAppScript =
                    """
                    |afterEvaluate {
                    |    tasks.named('postHogGenerateMapIdTaskRelease').configure {
                    |        doFirst { proguardMappingFiles.setFrom($mappingFiles) }
                    |    }
                    |}
                    """.trimMargin(),
            )

            val result = runner(GENERATE_TASK).buildAndFail()

            assertEquals(TaskOutcome.FAILED, result.task(GENERATE_TASK)?.outcome, name)
            assertTrue(result.output.contains("[PostHog]"), "$name: ${result.output}")
            assertTrue(result.output.contains(NOT_DEOBFUSCATED), "$name: ${result.output}")
            expectedPath?.let { assertTrue(result.output.contains(it), "$name: ${result.output}") }
        }
    }
}
