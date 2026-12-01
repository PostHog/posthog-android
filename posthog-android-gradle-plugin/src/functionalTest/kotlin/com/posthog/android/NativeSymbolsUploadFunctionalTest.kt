package com.posthog.android

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Runs the plugin against a real Android app project per supported AGP
 * version. The merged native libs directory and its `merge<Variant>NativeLibs`
 * producer are AGP internals, so these tests pin that the explicit upload
 * task depends on the producer and receives the merged `.so` files, across
 * the oldest supported AGP and a current one.
 *
 * The plugin compiles against AGP as `compileOnly`, so it must share a
 * classloader with AGP in the test build: both go on the root project's
 * buildscript classpath instead of TestKit's `withPluginClasspath`.
 */
@RunWith(Parameterized::class)
internal class NativeSymbolsUploadFunctionalTest(
    private val agpVersion: String,
    private val gradleVersion: String?,
) {
    @get:Rule
    val projectDir = TemporaryFolder()

    companion object {
        private const val HOG = "hog"
        private const val POSTHOG_CLI = "posthog-cli"
        private const val FAKE_CLI_ENVIRONMENT_LOG = "fake-cli-environment.txt"
        private const val MAP_ID_FILE = "posthog-proguard-map-id.properties"
        private const val MAP_ID_PROPERTY = "io.posthog.proguard.mapid"
        private const val HOG_NATIVE_UPLOAD = "error-tracking upload"
        private const val HOG_TEXT_OUTPUT = "-o text"

        // AGP 8.0.x cannot run on Gradle 9 (it calls the removed
        // DependencyHandler.module), so that leg pins the last Gradle 8
        // this repo built with; null runs the current TestKit Gradle.
        @JvmStatic
        @Parameterized.Parameters(name = "AGP {0} on Gradle {1}")
        fun agpVersions(): Collection<Array<String?>> =
            listOf(
                arrayOf("8.0.2", "8.12"),
                arrayOf("8.9.1", null),
            )

        private val pluginClasspath: String by lazy {
            val metadata =
                NativeSymbolsUploadFunctionalTest::class.java.classLoader
                    .getResource("plugin-under-test-metadata.properties")
                    ?: error("plugin-under-test-metadata.properties not on the test classpath")
            val properties = metadata.openStream().use { Properties().apply { load(it) } }
            properties
                .getProperty("implementation-classpath")
                .split(File.pathSeparator)
                .joinToString(", ") { "'${it.replace("\\", "\\\\")}'" }
        }
    }

    private fun setUpProject(
        uploadNativeSymbols: Boolean,
        includeNativeSymbolSources: Boolean = false,
        minifyEnabled: Boolean = false,
        skipOnConflict: Boolean? = null,
        force: Boolean? = null,
        cliName: String = HOG,
    ): File {
        val fakeCliLog = File(projectDir.root, "fake-cli-args.txt")
        // The task picks hog's or posthog-cli's command line from the file name.
        val fakeCli = File(projectDir.root, "fake-bin/$cliName")
        fakeCli.parentFile.mkdirs()
        fakeCli.writeText(
            "#!/bin/sh\necho \"$@\" >> ${fakeCliLog.absolutePath}\n" +
                "env | grep '^HOG_' | sort >> ${File(projectDir.root, FAKE_CLI_ENVIRONMENT_LOG).absolutePath}\n" +
                "exit 0\n",
        )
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
                    classpath 'com.android.tools.build:gradle:$agpVersion'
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
        File(app, "src/main/jniLibs/arm64-v8a").mkdirs()
        File(app, "src/main/jniLibs/arm64-v8a/libfake.so").writeBytes(byteArrayOf(0x7f, 0x45, 0x4c, 0x46))

        var minifyBlock = ""
        if (minifyEnabled) {
            // A kept-but-obfuscated class makes R8 write a non-empty mapping, so the
            // mapping upload task has something to run on.
            File(app, "src/main/java/com/posthog/test").mkdirs()
            File(app, "src/main/java/com/posthog/test/Placeholder.java").writeText(
                """
                package com.posthog.test;

                public class Placeholder {
                    public static String tag() {
                        return "placeholder";
                    }
                }
                """.trimIndent(),
            )
            File(app, "proguard-rules.pro").writeText(
                "-keep,allowobfuscation class com.posthog.test.** { *; }\n",
            )
            minifyBlock =
                """
                |    buildTypes {
                |        release {
                |            minifyEnabled true
                |            proguardFiles 'proguard-rules.pro'
                |        }
                |    }
                """.trimMargin()
        }

        File(app, "build.gradle").writeText(
            """
            apply plugin: 'com.android.application'
            apply plugin: 'com.posthog.android'

            android {
                namespace 'com.posthog.test'
                compileSdk 34
                defaultConfig {
                    minSdk 23
                    versionCode 1
                    versionName '1.0'
                }
            $minifyBlock
            }

            posthog {
                uploadNativeSymbols = $uploadNativeSymbols
                includeNativeSymbolSources = $includeNativeSymbolSources
                ${skipOnConflict?.let { "skipOnConflict = $it" }.orEmpty()}
                ${force?.let { "force = $it" }.orEmpty()}
            }

            tasks.withType(com.posthog.android.PostHogCliExecTask).configureEach {
                postHogExecutable = '${fakeCli.absolutePath}'
            }
            """.trimIndent(),
        )
        return fakeCliLog
    }

    private fun runner(vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDir.root)
            .apply { gradleVersion?.let { withGradleVersion(it) } }
            .withArguments(*arguments)

    @Test
    fun `explicit invocation depends on the merge task and uploads the merged libs`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = false, includeNativeSymbolSources = true)

        val result = runner(":app:uploadPostHogNativeSymbolsDebug", "--stacktrace").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:mergeDebugNativeLibs")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogNativeSymbolsDebug")?.outcome)

        val cliArgs = fakeCliLog.readText()
        assertTrue(cliArgs.startsWith("$HOG_NATIVE_UPLOAD "), "got: $cliArgs")
        assertTrue(cliArgs.contains("--kind elf"), "got: $cliArgs")
        assertTrue(cliArgs.contains("--include-source"), "got: $cliArgs")
        assertTrue(cliArgs.trim().endsWith(HOG_TEXT_OUTPUT), "got: $cliArgs")
        assertFalse(cliArgs.contains("--skip-on-conflict"), "got: $cliArgs")
        assertFalse(cliArgs.contains("--force"), "got: $cliArgs")
        assertFalse(result.output.contains("posthog-cli is deprecated"), result.output)
        val directory = cliArgs.substringAfter("$HOG_NATIVE_UPLOAD ").trim().split(" ").first()
        val mergedLibs = File(directory).walkTopDown().filter { it.extension == "so" }.toList()
        assertTrue(mergedLibs.any { it.name == "libfake.so" }, "merged dir $directory had: $mergedLibs")
    }

    @Test
    fun `symbol uploads forward skip on conflict`() {
        val fakeCliLog =
            setUpProject(
                uploadNativeSymbols = false,
                includeNativeSymbolSources = true,
                minifyEnabled = true,
                skipOnConflict = true,
            )

        val result =
            runner(":app:uploadPostHogNativeSymbolsRelease", ":app:uploadPostHogProguardMappingsRelease").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        val invocations = fakeCliLog.readLines()
        assertEquals(2, invocations.size, "got: $invocations")
        assertTrue(invocations.single { it.contains("--kind elf") }.contains("--include-source"))
        assertTrue(invocations.all { it.contains("--skip-on-conflict") }, "got: $invocations")
        assertFalse(invocations.any { it.contains("--force") }, "got: $invocations")
    }

    @Test
    fun `symbol uploads forward force`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = false, minifyEnabled = true, force = true)

        val result =
            runner(":app:uploadPostHogNativeSymbolsRelease", ":app:uploadPostHogProguardMappingsRelease").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        val invocations = fakeCliLog.readLines()
        assertEquals(2, invocations.size, "got: $invocations")
        assertTrue(invocations.all { it.contains("--force") }, "got: $invocations")
        assertFalse(invocations.any { it.contains("--skip-on-conflict") }, "got: $invocations")
    }

    @Test
    fun `native symbol upload task properties can override the extension`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = false, skipOnConflict = true)
        File(projectDir.root, "app/build.gradle").appendText(
            """

            tasks.withType(com.posthog.android.PostHogUploadNativeSymbolsTask).configureEach {
                skipOnConflict = false
                force = true
            }
            """.trimIndent(),
        )

        val result = runner(":app:uploadPostHogNativeSymbolsRelease").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        val cliArgs = fakeCliLog.readText()
        assertTrue(cliArgs.contains("--force"), "got: $cliArgs")
        assertFalse(cliArgs.contains("--skip-on-conflict"), "got: $cliArgs")
    }

    @Test
    fun `native symbol uploads reject conflicting flags`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = false, skipOnConflict = true, force = true)

        val result = runner(":app:uploadPostHogNativeSymbolsRelease").buildAndFail()

        assertEquals(TaskOutcome.FAILED, result.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        assertTrue(result.output.contains("skipOnConflict and force cannot both be set"), result.output)
        assertFalse(fakeCliLog.exists(), "the CLI must not run with conflicting flags")
    }

    @Test
    fun `symbol uploads keep conflict options off by default`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = false, minifyEnabled = true)

        val result =
            runner(":app:uploadPostHogNativeSymbolsRelease", ":app:uploadPostHogProguardMappingsRelease").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        val invocations = fakeCliLog.readLines()
        assertEquals(2, invocations.size, "got: $invocations")
        assertFalse(invocations.any { it.contains("--skip-on-conflict") || it.contains("--force") }, "got: $invocations")
    }

    @Test
    fun `proguard task overrides do not change native upload conflict options`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = false, minifyEnabled = true, skipOnConflict = true)
        File(projectDir.root, "app/build.gradle").appendText(
            """

            tasks.withType(com.posthog.android.PostHogUploadProguardMappingsTask).configureEach {
                skipOnConflict = false
                force = true
            }
            """.trimIndent(),
        )

        val result =
            runner(":app:uploadPostHogNativeSymbolsRelease", ":app:uploadPostHogProguardMappingsRelease").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        val invocations = fakeCliLog.readLines()
        val nativeArgs = invocations.single { it.contains("--kind elf") }
        val proguardArgs = invocations.single { it.contains("--kind proguard") }
        assertTrue(nativeArgs.contains("--skip-on-conflict"), "got: $nativeArgs")
        assertFalse(nativeArgs.contains("--force"), "got: $nativeArgs")
        assertTrue(proguardArgs.contains("--force"), "got: $proguardArgs")
        assertFalse(proguardArgs.contains("--skip-on-conflict"), "got: $proguardArgs")
    }

    @Test
    fun `proguard uploads reject conflicting extension options`() {
        val fakeCliLog =
            setUpProject(uploadNativeSymbols = false, minifyEnabled = true, skipOnConflict = true, force = true)

        val result = runner(":app:uploadPostHogProguardMappingsRelease").buildAndFail()

        assertEquals(TaskOutcome.FAILED, result.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        assertTrue(result.output.contains("skipOnConflict and force cannot both be set"), result.output)
        assertFalse(fakeCliLog.exists(), "the CLI must not run with conflicting flags")
    }

    @Test
    fun `assemble triggers the upload only when opted in`() {
        setUpProject(uploadNativeSymbols = true)
        val scheduled = runner(":app:assembleRelease", "--dry-run").build()
        assertTrue(scheduled.output.contains(":app:uploadPostHogNativeSymbolsRelease"), scheduled.output)
    }

    @Test
    fun `assemble does not trigger the upload without the opt-in`() {
        setUpProject(uploadNativeSymbols = false)
        val scheduled = runner(":app:assembleRelease", "--dry-run").build()
        assertFalse(scheduled.output.contains(":app:uploadPostHogNativeSymbolsRelease"), scheduled.output)
    }

    @Test
    fun `a failed build does not upload symbols`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = true)
        // AGP registers variant tasks in afterEvaluate, so the wiring must
        // wait for them; a configuration-time lookup would fail the build
        // before anything runs and satisfy the assertions vacuously
        File(projectDir.root, "app/build.gradle").appendText(
            """

            def boom = tasks.register('boom') {
                dependsOn tasks.named('mergeReleaseNativeLibs')
                doLast { throw new GradleException('post-merge failure') }
            }
            afterEvaluate {
                tasks.named('assembleRelease') { dependsOn boom }
            }
            """.trimIndent(),
        )

        val result = runner(":app:assembleRelease").buildAndFail()

        // the failure happened after the native libs were merged, so the
        // upload had everything it needs and skipping it was a decision
        assertTrue(result.output.contains("post-merge failure"), result.output)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:mergeReleaseNativeLibs")?.outcome)
        val upload = result.task(":app:uploadPostHogNativeSymbolsRelease")
        assertTrue(
            upload == null || upload.outcome == TaskOutcome.SKIPPED,
            "expected no upload after a failed build, got: ${upload?.outcome}",
        )
        assertFalse(fakeCliLog.exists(), "the CLI must not run for a failed build")
    }

    @Test
    fun `supports the configuration cache on the hooked release path`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = true, skipOnConflict = true)
        // a non-cache warm-up stabilizes AGP's TestKit android.lock creation,
        // which can otherwise invalidate the first stored entry
        runner(":app:tasks").build()

        // assembleRelease is the path that attaches the finalizers and the
        // failure-tracker predicate, the code the configuration cache
        // previously could not serialize
        val first =
            runner(
                ":app:assembleRelease",
                "--configuration-cache",
                "--configuration-cache-problems=fail",
            ).build()
        assertTrue(first.output.contains("Configuration cache entry stored"), first.output)
        assertEquals(TaskOutcome.SUCCESS, first.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        assertEquals(1, fakeCliLog.readLines().size, "the CLI must run once for a successful hooked build")
        File(projectDir.root, "app/src/main/jniLibs/arm64-v8a/libfake.so").appendBytes(byteArrayOf(1))

        val second =
            runner(
                ":app:assembleRelease",
                "--configuration-cache",
                "--configuration-cache-problems=fail",
            ).build()
        assertTrue(second.output.contains("Reusing configuration cache"), second.output)
        assertEquals(TaskOutcome.SUCCESS, second.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        assertEquals(2, fakeCliLog.readLines().size, "changed native libraries must upload on the reused configuration")
        assertTrue(fakeCliLog.readLines().all { it.contains("--skip-on-conflict") }, fakeCliLog.readText())
    }

    @Test
    fun `debuggable variants are not hooked even when opted in`() {
        setUpProject(uploadNativeSymbols = true)
        val scheduled = runner(":app:assembleDebug", "--dry-run").build()
        assertFalse(scheduled.output.contains(":app:uploadPostHogNativeSymbolsDebug"), scheduled.output)
    }

    @Test
    fun `warns about the deprecated release mode on configuration-cache-reused builds`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = false, minifyEnabled = true, skipOnConflict = true)
        // a non-cache warm-up stabilizes AGP's TestKit android.lock creation,
        // which can otherwise invalidate the first stored entry
        runner(":app:tasks").build()

        // --rerun-tasks on both runs keeps the cache key identical while forcing the upload task
        // to execute on the reused entry, where a configuration-time warning cannot fire.
        val arguments =
            arrayOf(
                ":app:uploadPostHogProguardMappingsRelease",
                "--rerun-tasks",
                "--configuration-cache",
                "--configuration-cache-problems=fail",
                "-Pposthog.releaseMode=event",
            )
        val warning = "is deprecated and ignored"

        val first = runner(*arguments).build()
        assertTrue(first.output.contains("Configuration cache entry stored"), first.output)
        assertEquals(TaskOutcome.SUCCESS, first.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        assertTrue(first.output.contains(warning), first.output)

        val second = runner(*arguments).build()
        assertTrue(second.output.contains("Reusing configuration cache"), second.output)
        assertEquals(TaskOutcome.SUCCESS, second.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        assertTrue(second.output.contains(warning), second.output)
        val invocations = fakeCliLog.readLines()
        assertEquals(2, invocations.size, "got: $invocations")
        assertTrue(invocations.all { it.contains("--skip-on-conflict") }, "got: $invocations")
    }

    @Test
    fun `a configured posthog-cli runs with its command lines`() {
        val fakeCliLog =
            setUpProject(
                uploadNativeSymbols = false,
                minifyEnabled = true,
                cliName = POSTHOG_CLI,
            )

        val result =
            runner(":app:uploadPostHogNativeSymbolsRelease", ":app:uploadPostHogProguardMappingsRelease").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        val invocations = fakeCliLog.readLines()
        assertEquals(2, invocations.size, "got: $invocations")
        assertTrue(invocations.any { it.startsWith("symbol-sets upload --directory ") }, "got: $invocations")
        assertTrue(invocations.any { it.startsWith("exp proguard upload --path ") }, "got: $invocations")
        assertFalse(invocations.any { it.contains(HOG_TEXT_OUTPUT) }, "got: $invocations")
        assertTrue(
            result.output.contains(
                "[PostHog] posthog-cli is deprecated and replaced by hog, PostHog's new CLI. Install hog to keep " +
                    "uploading: https://posthog.com/docs/cli/migrating",
            ),
            result.output,
        )
    }

    @Test
    fun `proguard upload passes the map id and release to hog`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = false, minifyEnabled = true)
        File(projectDir.root, "app/build.gradle").appendText(
            """

            tasks.withType(com.posthog.android.PostHogCliExecTask).configureEach {
                postHogHost = 'https://eu.i.posthog.com'
            }
            """.trimIndent(),
        )

        val result = runner(":app:uploadPostHogProguardMappingsRelease").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        val mapIdFile = projectDir.root.walkTopDown().single { it.name == MAP_ID_FILE }
        val mapId = mapIdFile.inputStream().use { Properties().apply { load(it) } }.getProperty(MAP_ID_PROPERTY)
        val cliArgs = fakeCliLog.readText().trim()
        assertTrue(cliArgs.startsWith("error-tracking upload "), "got: $cliArgs")
        assertTrue(cliArgs.contains("mapping.txt --kind proguard --map-id $mapId "), "got: $cliArgs")
        assertTrue(
            cliArgs.contains("--release-name com.posthog.test --release-version 1.0 --build 1 "),
            "got: $cliArgs",
        )
        assertTrue(cliArgs.endsWith(HOG_TEXT_OUTPUT), "got: $cliArgs")
        // Without a configured key, hog must keep its OIDC or saved login, which use the app host.
        val hogEnvironment = File(projectDir.root, FAKE_CLI_ENVIRONMENT_LOG).readLines()
        assertEquals(listOf("HOG_HOST=https://eu.posthog.com"), hogEnvironment)
    }

    @Test
    fun `hog gets posthog-cli variables under their hog names with one warning per build`() {
        val fakeCliLog = setUpProject(uploadNativeSymbols = false, minifyEnabled = true)
        val inheritedEnvironment =
            System.getenv().filterKeys { name ->
                !name.startsWith("HOG_") && !name.startsWith("POSTHOG_") && name !in setOf("DEPOT_JOB_URL", "GITLAB_CI")
            }
        val legacyKey = "phx_legacy_key"

        val result =
            runner(":app:uploadPostHogNativeSymbolsRelease", ":app:uploadPostHogProguardMappingsRelease")
                .withEnvironment(inheritedEnvironment + mapOf("POSTHOG_CLI_API_KEY" to legacyKey, "GITHUB_ACTIONS" to "true"))
                .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogNativeSymbolsRelease")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:uploadPostHogProguardMappingsRelease")?.outcome)
        assertEquals(2, fakeCliLog.readLines().size)
        val hogEnvironment = File(projectDir.root, FAKE_CLI_ENVIRONMENT_LOG).readLines()
        assertEquals(listOf("HOG_PERSONAL_API_KEY=$legacyKey", "HOG_PERSONAL_API_KEY=$legacyKey"), hogEnvironment)

        assertEquals(1, result.output.split("[PostHog] POSTHOG_CLI_API_KEY is a posthog-cli variable.").size - 1, result.output)
        assertEquals(1, result.output.split("[PostHog] This build runs in GitHub Actions").size - 1, result.output)
        assertFalse(result.output.contains(legacyKey), result.output)
    }

    @Test
    fun `the posthog-cli deprecation prints once per build`() {
        setUpProject(uploadNativeSymbols = false, minifyEnabled = true, cliName = POSTHOG_CLI)

        val result = runner(":app:uploadPostHogNativeSymbolsRelease", ":app:uploadPostHogProguardMappingsRelease").build()

        assertEquals(1, result.output.split("[PostHog] posthog-cli is deprecated").size - 1, result.output)
    }

    @Test
    fun `a hog run that needs a login points at hog auth migrate`() {
        setUpProject(uploadNativeSymbols = false, minifyEnabled = true)
        File(projectDir.root, "fake-bin/$HOG").apply {
            writeText("#!/bin/sh\necho \"hog couldn't find PostHog credentials.\" >&2\nexit 3\n")
            setExecutable(true)
        }

        val result = runner(":app:uploadPostHogProguardMappingsRelease").buildAndFail()

        assertTrue(
            result.output.contains(
                "To log in, run `hog auth migrate` when posthog-cli is logged in on this machine, or `hog auth login`.",
            ),
            result.output,
        )
    }
}
