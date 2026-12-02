package com.posthog.jvm

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs `com.posthog.jvm` in a plain JVM build, the oldest supported Gradle and the current one,
 * with a shell script named hog standing in for hog.
 *
 * The build has no Android Gradle plugin on its classpath, which the plugin jar only compiles
 * against, so every test also proves that the plugin loads without it.
 */
@RunWith(Parameterized::class)
internal class JvmSourcesUploadFunctionalTest(
    private val gradleVersion: String?,
) {
    @get:Rule
    val projectDir = TemporaryFolder()

    private lateinit var cliLog: File

    // Every Java and Kotlin file the CLI received, as a "FILE <path>" line followed by its text.
    private lateinit var cliFiles: File

    // Gradle resolves the project directory to its canonical path, which differs from the
    // temporary folder's path on macOS (/private/var instead of /var).
    private val root: File get() = projectDir.root.canonicalFile

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "Gradle {0}")
        fun gradleVersions(): Collection<Array<String?>> = listOf(arrayOf("8.12"), arrayOf(null))

        private val pluginClasspath: String by lazy {
            val metadata =
                JvmSourcesUploadFunctionalTest::class.java.classLoader
                    .getResource("plugin-under-test-metadata.properties")
                    ?: error("plugin-under-test-metadata.properties not on the test classpath")
            val properties = metadata.openStream().use { Properties().apply { load(it) } }
            properties
                .getProperty("implementation-classpath")
                .split(File.pathSeparator)
                .joinToString(", ") { "'${it.replace("\\", "\\\\")}'" }
        }
    }

    @Before
    fun setUp() {
        // The fake CLI is a shell script.
        Assume.assumeFalse(System.getProperty("os.name").lowercase().contains("win"))
        cliLog = File(root, "cli-args.txt")
        cliFiles = File(root, "cli-files.txt")
    }

    // The task runs a configured path as hog only when its file is named hog.
    private val fakeHog: File get() = File(root, "fake-bin/hog")

    /**
     * Writes the build. With [exitCode] 0 the fake hog writes posthog-meta.properties into the
     * --meta-out directory, as an upload does. With any other code it writes nothing and exits
     * with it, as hog does when an upload fails (1), when it does not know the command (2), or
     * when it finds no credentials (3).
     */
    private fun setUpProject(
        plugins: String = "id 'java'",
        posthogBlock: String = "",
        exitCode: Int = 0,
    ) {
        fakeHog.parentFile.mkdirs()
        fakeHog.writeText(
            """
            |#!/bin/sh
            |echo "$@" >> '${cliLog.absolutePath}'
            |meta=''
            |prev=''
            |for arg in "$@"; do
            |  if [ "${'$'}prev" = '--meta-out' ]; then meta="${'$'}arg"; fi
            |  prev="${'$'}arg"
            |done
            |shift 2
            |for arg in "$@"; do
            |  case "${'$'}arg" in -*) break;; esac
            |  find "${'$'}arg" -type f | sort | while read -r file; do
            |    echo "FILE ${'$'}file" >> '${cliFiles.absolutePath}'
            |    cat "${'$'}file" >> '${cliFiles.absolutePath}'
            |  done
            |done
            |if [ $exitCode -ne 0 ]; then
            |  echo 'error: the upload failed' >&2
            |  exit $exitCode
            |fi
            |mkdir -p "${'$'}meta"
            |printf 'io.posthog.proguard.mapid=fake-id\n' > "${'$'}meta/posthog-meta.properties"
            """.trimMargin() + "\n",
        )
        fakeHog.setExecutable(true)

        File(root, "settings.gradle").writeText("rootProject.name = 'demo-app'\n")
        File(root, "build.gradle").writeText(
            """
            buildscript {
                dependencies {
                    classpath files($pluginClasspath)
                }
            }
            plugins {
                $plugins
            }
            apply plugin: 'com.posthog.jvm'

            repositories {
                mavenCentral()
            }

            posthog {
                cliExecutable = '${fakeHog.absolutePath}'
                $posthogBlock
            }
            """.trimIndent(),
        )
        File(root, "src/main/java/com/acme").mkdirs()
        File(root, "src/main/java/com/acme/App.java").writeText(
            "package com.acme;\n\npublic class App {}\n",
        )
    }

    /**
     * Runs the build with CI set to [ci], or unset when it is null, and no other CI variable.
     * [pathPrefix] goes before the PATH entries.
     */
    private fun runner(
        vararg arguments: String,
        ci: String? = "true",
        pathPrefix: File? = null,
    ): GradleRunner {
        val environment = System.getenv().toMutableMap()
        listOf("CI", "JENKINS_URL", "TF_BUILD", "TEAMCITY_VERSION", "CODEBUILD_BUILD_ID").forEach { environment.remove(it) }
        ci?.let { environment["CI"] = it }
        pathPrefix?.let { environment["PATH"] = "${it.absolutePath}${File.pathSeparator}${environment["PATH"].orEmpty()}" }
        return GradleRunner.create()
            .withProjectDir(projectDir.root)
            .withEnvironment(environment)
            .apply { gradleVersion?.let { withGradleVersion(it) } }
            .withArguments(*arguments, "--configuration-cache", "--stacktrace")
    }

    private fun jarEntry(name: String): String? =
        ZipFile(File(root, "build/libs/demo-app.jar")).use { jar ->
            jar.getEntry(name)?.let { entry -> jar.getInputStream(entry).bufferedReader().readText() }
        }

    @Test
    fun `the jar carries the id the CLI wrote, and the upload runs on every build`() {
        setUpProject()

        val first = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, first.task(":uploadPostHogJvmSources")?.outcome)
        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
        assertEquals(
            "error-tracking process ${File(root, "src/main/java")} " +
                "${File(root, "build/generated/sources/annotationProcessor/java/main")} " +
                "--kind jvm --meta-out ${File(root, "build/generated/posthog/main")} " +
                "--release-name demo-app -o text",
            cliLog.readLines().single(),
        )

        val second = runner("jar").build()

        assertTrue(second.output.contains("Reusing configuration cache"), second.output)
        assertEquals(TaskOutcome.SUCCESS, second.task(":uploadPostHogJvmSources")?.outcome)
        assertEquals(2, cliLog.readLines().size)
    }

    @Test
    fun `configured values and Kotlin sources reach the CLI`() {
        setUpProject(
            plugins = "id 'org.jetbrains.kotlin.jvm' version '${System.getProperty("kotlinVersion")}'",
            posthogBlock =
                """
                releaseName = 'billing'
                releaseVersion = '1.4.0'
                additionalSourceDirs.from('shared/src/main/java')
                """.trimIndent(),
        )
        File(root, "src/main/kotlin/com/acme").mkdirs()
        File(root, "src/main/kotlin/com/acme/Billing.kt").writeText("package com.acme\n")
        File(root, "shared/src/main/java").mkdirs()

        runner("uploadPostHogJvmSources").build()

        val args = cliLog.readLines().single()
        for (dir in listOf("src/main/kotlin", "src/main/java", "shared/src/main/java")) {
            assertTrue(args.contains(" ${File(root, dir)} "), args)
        }
        assertTrue(args.endsWith("--release-name billing --release-version 1.4.0 -o text"), args)
    }

    @Test
    fun `sources that an annotation processor generates are uploaded on a clean build`() {
        setUpProject()
        File(root, "settings.gradle").appendText("include 'processor'\n")
        File(root, "build.gradle").appendText("\ndependencies { annotationProcessor project(':processor') }\n")
        File(root, "processor/build.gradle").apply { parentFile.mkdirs() }.writeText("plugins { id 'java' }\n")
        File(root, "processor/src/main/resources/META-INF/services").mkdirs()
        File(root, "processor/src/main/resources/META-INF/services/javax.annotation.processing.Processor")
            .writeText("com.acme.processor.Generator\n")
        File(root, "processor/src/main/java/com/acme/processor").mkdirs()
        File(root, "processor/src/main/java/com/acme/processor/Generator.java").writeText(
            """
            package com.acme.processor;

            import java.io.IOException;
            import java.io.Writer;
            import java.util.Set;
            import javax.annotation.processing.AbstractProcessor;
            import javax.annotation.processing.RoundEnvironment;
            import javax.annotation.processing.SupportedAnnotationTypes;
            import javax.lang.model.SourceVersion;
            import javax.lang.model.element.TypeElement;

            @SupportedAnnotationTypes("*")
            public class Generator extends AbstractProcessor {
                private boolean generated;

                @Override
                public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
                    if (generated) return false;
                    generated = true;
                    try (Writer writer = processingEnv.getFiler().createSourceFile("com.acme.AppMapper").openWriter()) {
                        writer.write("package com.acme;\n\npublic class AppMapper {}\n");
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                    return false;
                }

                @Override
                public SourceVersion getSupportedSourceVersion() {
                    return SourceVersion.latestSupported();
                }
            }
            """.trimIndent(),
        )

        runner("uploadPostHogJvmSources").build()

        val generated = File(root, "build/generated/sources/annotationProcessor/java/main/com/acme/AppMapper.java")
        assertTrue(cliFiles.readText().contains("FILE $generated\npackage com.acme;"), cliFiles.readText())
    }

    @Test
    fun `Java sources in another encoding reach the CLI as UTF-8`() {
        setUpProject()
        File(root, "build.gradle").appendText("\ntasks.withType(JavaCompile).configureEach { options.encoding = 'ISO-8859-1' }\n")
        File(root, "src/main/java/com/acme/App.java").writeBytes(
            "package com.acme;\n\n// Précis: été\npublic class App {}\n".toByteArray(Charsets.ISO_8859_1),
        )

        runner("jar").build()

        val copy = File(root, "build/tmp/uploadPostHogJvmSources/utf8-sources/0/com/acme/App.java")
        assertTrue(cliLog.readText().contains(" ${copy.parentFile.parentFile.parentFile} "), cliLog.readText())
        assertTrue(cliFiles.readText(Charsets.UTF_8).contains("FILE $copy\npackage com.acme;\n\n// Précis: été\n"), cliFiles.readText())
    }

    @Test
    fun `a run without credentials ships no id, and fails only when the upload is required`() {
        setUpProject(exitCode = 3)

        val skipped = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, skipped.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(skipped.output.contains("it found no PostHog credentials"), skipped.output)
        assertNull(jarEntry("posthog-meta.properties"))

        val required = runner("jar", "-Pposthog.requireUpload=true").buildAndFail()

        assertEquals(TaskOutcome.FAILED, required.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(required.output.contains("it found no PostHog credentials"), required.output)
    }

    @Test
    fun `a failed upload ships no id, and fails the build only when the upload is required`() {
        setUpProject()
        runner("jar").build()
        assertTrue(jarEntry("posthog-meta.properties") != null)
        setUpProject(exitCode = 1)

        val optional = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, optional.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(optional.output.contains("hog exited with code 1"), optional.output)
        assertNull(jarEntry("posthog-meta.properties"))

        val required = runner("jar", "-Pposthog.requireUpload=true").buildAndFail()

        assertEquals(TaskOutcome.FAILED, required.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(required.output.contains("hog exited with code 1"), required.output)
    }

    @Test
    fun `a build outside CI skips the upload unless the upload is required`() {
        setUpProject()
        runner("jar").build()
        assertTrue(jarEntry("posthog-meta.properties") != null)

        val local = runner("jar", ci = null).build()

        assertTrue(local.output.contains("this is not a CI build"), local.output)
        assertNull(jarEntry("posthog-meta.properties"))
        assertEquals(1, cliLog.readLines().size)

        runner("jar", ci = "false").build()
        assertEquals(1, cliLog.readLines().size)

        runner("jar", "-Pposthog.requireUpload=true", ci = null).build()

        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `an offline build skips the upload`() {
        setUpProject()

        val offline = runner("jar", "--offline").build()

        assertTrue(offline.output.contains("Gradle runs offline"), offline.output)
        assertFalse(cliLog.exists())
    }

    @Test
    fun `a java-library project skips the upload unless it packages an application`() {
        setUpProject(plugins = "id 'java-library'")

        val library = runner("jar").build()

        assertTrue(library.output.contains("so it is a library"), library.output)
        assertFalse(cliLog.exists())

        setUpProject(plugins = "id 'java-library'\n    id 'application'")
        runner("jar").build()

        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `a build whose compileJava reads processResources has no task cycle`() {
        setUpProject()
        // Spring Boot's setup for additional configuration metadata.
        File(root, "build.gradle").appendText("\ntasks.named('compileJava') { inputs.files(tasks.named('processResources')) }\n")

        val result = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":uploadPostHogJvmSources")?.outcome)
        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `a blank cliExecutable looks for hog on PATH`() {
        setUpProject()
        File(root, "build.gradle").writeText(
            File(root, "build.gradle").readText().replace(Regex("cliExecutable = '.*'"), ""),
        )

        val result = runner("jar", "-Pposthog.cliExecutable=   ", pathPrefix = fakeHog.parentFile).build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":uploadPostHogJvmSources")?.outcome)
        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `posthog-cli skips the upload with a hint to install hog, and fails only when the upload is required`() {
        setUpProject()
        val postHogCli = File(root, "fake-bin/posthog-cli")
        fakeHog.renameTo(postHogCli)
        File(root, "build.gradle").writeText(
            File(root, "build.gradle").readText().replace(fakeHog.absolutePath, postHogCli.absolutePath),
        )

        val skipped = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, skipped.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(skipped.output.contains("Only hog uploads JVM sources"), skipped.output)
        assertTrue(skipped.output.contains("Install hog (npm install --save-dev hog"), skipped.output)
        assertFalse(cliLog.exists())
        assertNull(jarEntry("posthog-meta.properties"))

        val required = runner("jar", "-Pposthog.requireUpload=true").buildAndFail()

        assertEquals(TaskOutcome.FAILED, required.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(required.output.contains("Only hog uploads JVM sources"), required.output)
    }

    @Test
    fun `a hog that cannot start skips the upload, and fails only when the upload is required`() {
        setUpProject()
        fakeHog.writeText("#!/nonexistent/interpreter\n")

        val skipped = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, skipped.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(skipped.output.contains("Could not run hog"), skipped.output)
        assertNull(jarEntry("posthog-meta.properties"))

        val required = runner("jar", "-Pposthog.requireUpload=true").buildAndFail()

        assertEquals(TaskOutcome.FAILED, required.task(":uploadPostHogJvmSources")?.outcome)
    }

    @Test
    fun `a missing hog skips the upload, and fails only when the upload is required`() {
        setUpProject(posthogBlock = "cliExecutable = '/nonexistent/hog'")

        val skipped = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, skipped.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(skipped.output.contains("hog was not found"), skipped.output)
        assertNull(jarEntry("posthog-meta.properties"))

        val required = runner("jar", "-Pposthog.requireUpload=true").buildAndFail()

        assertEquals(TaskOutcome.FAILED, required.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(required.output.contains("hog was not found"), required.output)
    }

    @Test
    fun `a hog without JVM uploads skips the upload with a hint to update it`() {
        setUpProject(exitCode = 2)

        val skipped = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, skipped.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(skipped.output.contains("update it (hog upgrade)"), skipped.output)
        assertNull(jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `skip removes the id an earlier build packaged`() {
        setUpProject()
        runner("jar").build()
        assertTrue(jarEntry("posthog-meta.properties") != null)

        runner("jar", "-Pposthog.skip=true").build()

        assertNull(jarEntry("posthog-meta.properties"))
        assertEquals(1, cliLog.readLines().size)
    }
}
