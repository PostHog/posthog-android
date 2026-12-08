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

    private lateinit var hogLog: File

    // Every Java and Kotlin file hog received, as a "FILE <path>" line followed by its text.
    private lateinit var hogFiles: File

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
        // The fake hog is a shell script.
        Assume.assumeFalse(System.getProperty("os.name").lowercase().contains("win"))
        hogLog = File(root, "hog-args.txt")
        hogFiles = File(root, "hog-files.txt")
    }

    // Not named hog: a configured path runs as hog whatever its file name.
    private val fakeHog: File get() = File(root, "tools/fake-hog")

    /**
     * Writes the build. With [exitCode] 0 the fake hog writes posthog-meta.properties into the
     * --meta-out directory, as an upload does. With any other code it writes nothing and exits
     * with it, as hog does when an upload fails (1), when it does not know the command (2), or
     * when it finds no credentials (3). It prints [version] for `--version` without logging, and
     * exits with [versionExitCode].
     */
    private fun setUpProject(
        plugins: String = "id 'java'",
        posthogBlock: String = "",
        exitCode: Int = 0,
        version: String = "1.1.0",
        versionExitCode: Int = 0,
    ) {
        fakeHog.parentFile.mkdirs()
        fakeHog.writeText(
            """
            |#!/bin/sh
            |if [ "${'$'}1" = '--version' ]; then echo '$version'; exit $versionExitCode; fi
            |echo "$@" >> '${hogLog.absolutePath}'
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
            |    echo "FILE ${'$'}file" >> '${hogFiles.absolutePath}'
            |    cat "${'$'}file" >> '${hogFiles.absolutePath}'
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
                hogExecutable = '${fakeHog.absolutePath}'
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

    private fun jarEntry(
        name: String,
        jarName: String = "demo-app.jar",
    ): String? =
        ZipFile(File(root, "build/libs/$jarName")).use { jar ->
            jar.getEntry(name)?.let { entry -> jar.getInputStream(entry).bufferedReader().readText() }
        }

    @Test
    fun `the jar carries the id hog wrote, and the upload runs on every build`() {
        setUpProject()

        val first = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, first.task(":uploadPostHogJvmSources")?.outcome)
        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
        assertEquals(
            "error-tracking process ${File(root, "src/main/java")} " +
                "${File(root, "build/generated/sources/annotationProcessor/java/main")} " +
                "--kind jvm --meta-out ${File(root, "build/generated/posthog/main")} " +
                "--release-name=demo-app -o text",
            hogLog.readLines().single(),
        )

        val second = runner("jar").build()

        assertTrue(second.output.contains("Reusing configuration cache"), second.output)
        assertEquals(TaskOutcome.SUCCESS, second.task(":uploadPostHogJvmSources")?.outcome)
        assertEquals(2, hogLog.readLines().size)
    }

    /**
     * Writes a build whose `proguard` task stands in for ProGuard: it copies the jar to an
     * obfuscated jar and writes a mapping.
     */
    private fun setUpObfuscatedProject(version: String) {
        setUpProject(
            posthogBlock =
                """
                proguardTask = 'proguard'
                proguardMapping = layout.buildDirectory.file('proguard/mapping.txt')
                proguardJar = layout.buildDirectory.file('libs/demo-app-obfuscated.jar')
                """.trimIndent(),
            version = version,
        )
        File(root, "build.gradle").appendText(
            """

            abstract class FakeProguard extends DefaultTask {
                @InputFile abstract RegularFileProperty getInJar()
                @OutputFile abstract RegularFileProperty getOutJar()
                @OutputFile abstract RegularFileProperty getMapping()

                @TaskAction
                void obfuscate() {
                    java.nio.file.Files.copy(inJar.get().asFile.toPath(), outJar.get().asFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    mapping.get().asFile.text = 'com.acme.App -> a.a:\n'
                }
            }

            tasks.register('proguard', FakeProguard) {
                inJar = tasks.named('jar').flatMap { it.archiveFile }
                outJar = layout.buildDirectory.file('libs/demo-app-obfuscated.jar')
                mapping = layout.buildDirectory.file('proguard/mapping.txt')
            }
            """.trimIndent(),
        )
    }

    @Test
    fun `an obfuscated build uploads the mapping after ProGuard and puts the id into the jar ProGuard wrote`() {
        setUpObfuscatedProject(version = "1.1.1")

        val tooOld = runner("proguard").build()

        assertTrue(
            tooOld.output.contains(
                "hog 1.1.1 is too old to upload JVM sources with a ProGuard mapping. Run `hog upgrade` to get 1.2.0 or newer.",
            ),
            tooOld.output,
        )
        assertFalse(hogLog.exists())

        setUpObfuscatedProject(version = "1.2.0")
        val first = runner("proguard").build()

        assertEquals(TaskOutcome.SUCCESS, first.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(
            hogLog.readLines().single().contains(
                " --kind jvm --mapping ${File(root, "build/proguard/mapping.txt")} --meta-out ",
            ),
            hogLog.readText(),
        )
        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties", "demo-app-obfuscated.jar"))
        assertNull(jarEntry("posthog-meta.properties"))

        val second = runner("proguard").build()

        assertTrue(second.output.contains("Reusing configuration cache"), second.output)
        // The upload changed the jar ProGuard wrote, so ProGuard runs again, and the upload after it.
        assertEquals(TaskOutcome.SUCCESS, second.task(":proguard")?.outcome)
        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties", "demo-app-obfuscated.jar"))
    }

    @Test
    fun `configured values and Kotlin sources reach hog`() {
        setUpProject(
            plugins = "id 'org.jetbrains.kotlin.jvm' version '${System.getProperty("kotlinVersion")}'",
            posthogBlock =
                """
                releaseName = 'billing'
                releaseVersion = '1.4.0'
                additionalSourceDirs.from('shared/src/main/java', 'shared/src/main/javaa')
                """.trimIndent(),
        )
        File(root, "src/main/kotlin/com/acme").mkdirs()
        File(root, "src/main/kotlin/com/acme/Billing.kt").writeText("package com.acme\n")
        File(root, "shared/src/main/java").mkdirs()

        val result = runner("uploadPostHogJvmSources").build()

        val args = hogLog.readLines().single()
        for (dir in listOf("src/main/kotlin", "src/main/java", "shared/src/main/java")) {
            assertTrue(args.contains(" ${File(root, dir)} "), args)
        }
        assertTrue(
            result.output.contains("${File(root, "shared/src/main/javaa")} in additionalSourceDirs does not exist"),
            result.output,
        )
        assertTrue(args.endsWith("--release-name=billing --release-version=1.4.0 -o text"), args)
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
        assertTrue(hogFiles.readText().contains("FILE $generated\npackage com.acme;"), hogFiles.readText())
    }

    @Test
    fun `Java sources in another encoding reach hog as UTF-8`() {
        setUpProject()
        File(root, "build.gradle").appendText("\ntasks.withType(JavaCompile).configureEach { options.encoding = 'ISO-8859-1' }\n")
        File(root, "src/main/java/com/acme/App.java").writeBytes(
            "package com.acme;\n\n// Précis: été\npublic class App {}\n".toByteArray(Charsets.ISO_8859_1),
        )
        // A file that is UTF-8 already, as the sources of another module can be, stays as it is.
        File(root, "src/main/java/com/acme/Shared.java").writeText("package com.acme;\n\n// Précis: été\nclass Shared {}\n")

        runner("jar").build()

        val copy = File(root, "build/tmp/uploadPostHogJvmSources/utf8-sources/0/com/acme/App.java")
        assertTrue(hogLog.readText().contains(" ${copy.parentFile.parentFile.parentFile} "), hogLog.readText())
        // A root without Java files, such as the empty annotation processor output, needs no copy.
        assertTrue(
            hogLog.readText().contains(" ${File(root, "build/generated/sources/annotationProcessor/java/main")} "),
            hogLog.readText(),
        )
        assertTrue(hogFiles.readText(Charsets.UTF_8).contains("FILE $copy\npackage com.acme;\n\n// Précis: été\n"), hogFiles.readText())
        val shared = File(copy.parentFile, "Shared.java")
        assertTrue(hogFiles.readText(Charsets.UTF_8).contains("FILE $shared\npackage com.acme;\n\n// Précis: été\n"), hogFiles.readText())
        assertFalse(File(root, "build/tmp/uploadPostHogJvmSources/utf8-sources").exists())
    }

    @Test
    fun `the cleanup of the UTF-8 copies never reaches outside the build directory`() {
        setUpProject()
        File(root, "build.gradle").appendText("\ntasks.withType(JavaCompile).configureEach { options.encoding = 'ISO-8859-1' }\n")
        val elsewhere =
            File(
                root,
                "../elsewhere",
            ).apply { File(this, "utf8-sources/keep.txt").apply { parentFile.mkdirs() }.writeText("keep") }
        File(root, "build/tmp").mkdirs()
        try {
            java.nio.file.Files.createSymbolicLink(File(root, "build/tmp/uploadPostHogJvmSources").toPath(), elsewhere.toPath())
        } catch (e: Exception) {
            Assume.assumeNoException(e)
        }

        val result = runner("jar").build()

        assertTrue(result.output.contains("Could not copy the sources as UTF-8"), result.output)
        assertTrue(File(elsewhere, "utf8-sources/keep.txt").isFile)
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
        // A reused workspace can hold another file in the directory that goes into the jar.
        File(root, "build/generated/posthog/main/com/acme/Planted.class").apply { parentFile.mkdirs() }.writeText("planted")

        val local = runner("jar", ci = null).build()

        assertTrue(local.output.contains("this is not a CI build"), local.output)
        assertNull(jarEntry("posthog-meta.properties"))
        assertNull(jarEntry("com/acme/Planted.class"))
        assertEquals(1, hogLog.readLines().size)

        runner("jar", ci = "false").build()
        assertEquals(1, hogLog.readLines().size)

        runner("jar", "-Pposthog.requireUpload=true", ci = null).build()

        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `an offline build skips the upload, and fails when the upload is required`() {
        setUpProject()

        val offline = runner("jar", "--offline").build()

        assertTrue(offline.output.contains("Gradle runs offline"), offline.output)
        assertFalse(hogLog.exists())

        val required = runner("jar", "--offline", "-Pposthog.requireUpload=true").buildAndFail()

        assertTrue(required.output.contains("Gradle runs offline, so the required source upload can't run"), required.output)
        assertFalse(hogLog.exists())
    }

    @Test
    fun `a java-library project skips the upload`() {
        setUpProject(plugins = "id 'java-library'")

        val library = runner("jar").build()

        assertTrue(library.output.contains("so it is a library"), library.output)
        assertFalse(hogLog.exists())
    }

    // Its own project directory: a build script rewritten right after a build can reuse that
    // build's configuration cache entry.
    @Test
    fun `a java-library project that packages an application uploads`() {
        setUpProject(plugins = "id 'java-library'\n    id 'application'")

        runner("jar").build()

        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `a new id alone does not make tasks that take the runtime classpath run again`() {
        setUpProject()
        // A stand-in for test, which takes the runtime classpath the same way.
        File(root, "build.gradle").appendText(
            """

            abstract class ReadsClasspath extends DefaultTask {
                @Classpath abstract ConfigurableFileCollection getClasspath()
                @OutputFile abstract RegularFileProperty getReport()
                @TaskAction void read() { report.get().asFile.text = 'read' }
            }
            tasks.register('readsClasspath', ReadsClasspath) {
                classpath.from(sourceSets.main.runtimeClasspath)
                report = layout.buildDirectory.file('reads-classpath.txt')
            }
            """.trimIndent(),
        )
        runner("readsClasspath").build()
        // The next commit's build gets another release id, and so another file.
        fakeHog.writeText(fakeHog.readText().replace("fake-id", "next-id"))

        val next = runner("readsClasspath").build()

        assertEquals(
            "io.posthog.proguard.mapid=next-id\n",
            File(root, "build/generated/posthog/main/posthog-meta.properties").readText(),
        )
        assertEquals(TaskOutcome.UP_TO_DATE, next.task(":readsClasspath")?.outcome)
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
    fun `a blank hogExecutable looks for hog on PATH`() {
        setUpProject()
        val bin = File(root, "bin").apply { mkdirs() }
        fakeHog.copyTo(File(bin, "hog")).setExecutable(true)
        File(root, "build.gradle").writeText(
            File(root, "build.gradle").readText().replace(Regex("hogExecutable = '.*'"), ""),
        )

        val result = runner("jar", "-Pposthog.hogExecutable=   ", pathPrefix = bin).build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":uploadPostHogJvmSources")?.outcome)
        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `posthog-cli skips the upload with a hint to install hog, and fails only when the upload is required`() {
        setUpProject()
        val bin = File(root, "bin").apply { mkdirs() }
        File(bin, "posthog-cli").apply {
            writeText("#!/bin/sh\necho \"$@\" >> '${hogLog.absolutePath}'\n")
            setExecutable(true)
        }
        File(root, "build.gradle").writeText(
            File(root, "build.gradle").readText().replace(Regex("hogExecutable = '.*'"), "hogExecutable = 'posthog-cli'"),
        )

        val skipped = runner("jar", pathPrefix = bin).build()

        assertEquals(TaskOutcome.SUCCESS, skipped.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(skipped.output.contains("posthog-cli can't upload JVM sources. Install hog: npm install --save-dev hog"), skipped.output)
        assertFalse(hogLog.exists())
        assertNull(jarEntry("posthog-meta.properties"))

        val required = runner("jar", "-Pposthog.requireUpload=true", pathPrefix = bin).buildAndFail()

        assertEquals(TaskOutcome.FAILED, required.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(required.output.contains("posthog-cli can't upload JVM sources"), required.output)
    }

    @Test
    fun `a configured path that turns out to be posthog-cli skips the upload`() {
        setUpProject(version = "posthog-cli 0.18.10")

        val skipped = runner("jar").build()

        assertTrue(skipped.output.contains("posthog-cli can't upload JVM sources. Install hog:"), skipped.output)
        assertFalse(hogLog.exists())
        assertNull(jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `a hog older than the minimum skips the upload with a hint to upgrade, and fails only when the upload is required`() {
        setUpProject(version = "1.0.9")

        val skipped = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, skipped.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(
            skipped.output.contains("hog 1.0.9 is too old to upload JVM sources. Run `hog upgrade` to get 1.1.0 or newer."),
            skipped.output,
        )
        assertFalse(hogLog.exists())
        assertNull(jarEntry("posthog-meta.properties"))

        val required = runner("jar", "-Pposthog.requireUpload=true").buildAndFail()

        assertEquals(TaskOutcome.FAILED, required.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(required.output.contains("[PostHog] hog 1.0.9 is too old"), required.output)
        assertFalse(required.output.contains("Could not run hog"), required.output)
    }

    @Test
    fun `a version that does not parse counts as too old`() {
        setUpProject(version = "dev build")

        val skipped = runner("jar").build()

        assertTrue(skipped.output.contains("hog dev build is too old to upload JVM sources"), skipped.output)
        assertFalse(hogLog.exists())
    }

    @Test
    fun `a hog that does not start is reported as such, not as too old`() {
        // An npm launcher on a machine without node.
        setUpProject(version = "env: node: No such file or directory", versionExitCode = 127)

        val skipped = runner("jar").build()

        assertTrue(
            skipped.output.contains("`hog --version` exited with code 127: env: node: No such file or directory."),
            skipped.output,
        )
        assertFalse(skipped.output.contains("too old"), skipped.output)
        assertFalse(hogLog.exists())

        val required = runner("jar", "-Pposthog.requireUpload=true").buildAndFail()

        assertTrue(required.output.contains("[PostHog] Could not run hog: `hog --version` exited with code 127"), required.output)
        assertFalse(required.output.contains("Could not run hog ("), required.output)
    }

    @Test
    fun `a newer hog uploads, also a prerelease`() {
        setUpProject(version = "1.10.0-beta.1")

        runner("jar").build()

        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry("posthog-meta.properties"))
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
        setUpProject(posthogBlock = "hogExecutable = '/nonexistent/hog'")

        val skipped = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, skipped.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(skipped.output.contains("hog was not found"), skipped.output)
        assertNull(jarEntry("posthog-meta.properties"))

        val required = runner("jar", "-Pposthog.requireUpload=true").buildAndFail()

        assertEquals(TaskOutcome.FAILED, required.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(required.output.contains("hog was not found"), required.output)
    }

    @Test
    fun `a command hog rejects skips the upload and points at hog's output`() {
        // A new enough hog has the command, so exit code 2 means a setting it rejects.
        setUpProject(exitCode = 2)

        val skipped = runner("jar").build()

        assertEquals(TaskOutcome.SUCCESS, skipped.task(":uploadPostHogJvmSources")?.outcome)
        assertTrue(skipped.output.contains("did not accept the command or a setting. Its output above says which."), skipped.output)
        assertNull(jarEntry("posthog-meta.properties"))
    }

    @Test
    fun `skip removes the id an earlier build packaged`() {
        setUpProject()
        runner("jar").build()
        assertTrue(jarEntry("posthog-meta.properties") != null)

        runner("jar", "-Pposthog.skip=true").build()

        assertNull(jarEntry("posthog-meta.properties"))
        assertEquals(1, hogLog.readLines().size)
    }
}
