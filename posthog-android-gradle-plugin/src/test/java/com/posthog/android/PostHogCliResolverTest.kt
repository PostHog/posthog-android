package com.posthog.android

import org.gradle.api.logging.Logging
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class PostHogCliResolverTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val logger = Logging.getLogger(PostHogCliResolverTest::class.java)

    private val hog = PostHogCli.HOG.executableName
    private val postHogCli = PostHogCli.POSTHOG_CLI.executableName

    private val noInstallLocations = PostHogCli.entries.associateWith { emptyList<File>() }

    @Test
    fun `prefers hog over posthog-cli on PATH`() {
        val pathDirectory = temporaryFolder.newFolder("global-bin")
        createExecutable(File(pathDirectory, postHogCli))
        val pathHog = createExecutable(File(pathDirectory, hog))

        val resolved = resolveOnUnix(environment = mapOf("PATH" to pathDirectory.absolutePath))

        assertEquals(ResolvedPostHogCli(PostHogCli.HOG, pathHog.absolutePath), resolved)
    }

    @Test
    fun `prefers an installed hog over posthog-cli on PATH`() {
        val pathDirectory = temporaryFolder.newFolder("global-bin")
        createExecutable(File(pathDirectory, postHogCli))
        val installedHog = createExecutable(File(temporaryFolder.newFolder("local-bin"), hog))

        val resolved =
            resolveOnUnix(
                environment = mapOf("PATH" to pathDirectory.absolutePath),
                installLocations = noInstallLocations + (PostHogCli.HOG to listOf(installedHog)),
            )

        assertEquals(ResolvedPostHogCli(PostHogCli.HOG, installedHog.absolutePath), resolved)
    }

    @Test
    fun `falls back to posthog-cli when hog is not installed`() {
        val pathDirectory = temporaryFolder.newFolder("global-bin")
        val pathCli = createExecutable(File(pathDirectory, postHogCli))

        val resolved = resolveOnUnix(environment = mapOf("PATH" to pathDirectory.absolutePath))

        assertEquals(ResolvedPostHogCli(PostHogCli.POSTHOG_CLI, pathCli.absolutePath), resolved)
    }

    @Test
    fun `a configured bare posthog-cli skips hog`() {
        val pathDirectory = temporaryFolder.newFolder("global-bin")
        createExecutable(File(pathDirectory, hog))
        val pathCli = createExecutable(File(pathDirectory, postHogCli))

        val resolved = resolveOnUnix(configured = postHogCli, environment = mapOf("PATH" to pathDirectory.absolutePath))

        assertEquals(ResolvedPostHogCli(PostHogCli.POSTHOG_CLI, pathCli.absolutePath), resolved)
    }

    @Test
    fun `keeps PATH precedence over a React Native project-local CLI`() {
        val reactNativeRoot = temporaryFolder.newFolder("project")
        val androidRoot = File(reactNativeRoot, "android").apply { mkdirs() }
        createLauncher(reactNativeRoot, hog)
        val pathDirectory = temporaryFolder.newFolder("global-bin")
        val pathHog = createExecutable(File(pathDirectory, hog))
        createExecutable(File(pathDirectory, "node"))

        val resolved =
            resolveOnUnix(
                environment = mapOf("PATH" to pathDirectory.absolutePath),
                workingDirectory = androidRoot,
            )

        assertEquals(pathHog.absolutePath, resolved.executable)
    }

    @Test
    fun `keeps known global install precedence over a project-local CLI`() {
        val androidRoot = temporaryFolder.newFolder("android")
        createLauncher(androidRoot, postHogCli)
        val home = temporaryFolder.newFolder("home")
        val globalCli = createExecutable(File(home, ".posthog/posthog-cli"))
        createExecutable(File(home, ".nvm/versions/node/v22.0.0/bin/node"))

        val resolved =
            resolveOnUnix(
                configured = postHogCli,
                home = home,
                workingDirectory = androidRoot,
                installLocations = noInstallLocations + (PostHogCli.POSTHOG_CLI to listOf(globalCli)),
            )

        assertEquals(globalCli.absolutePath, resolved.executable)
    }

    @Test
    fun `finds a project-local CLI inside the Gradle root`() {
        val androidRoot = temporaryFolder.newFolder("android")
        val localHog = createLauncher(androidRoot, hog)
        val home = temporaryFolder.newFolder("home")
        createExecutable(File(home, ".nvm/versions/node/v22.0.0/bin/node"))

        val resolved = resolveOnUnix(home = home, workingDirectory = androidRoot)

        assertEquals(ResolvedPostHogCli(PostHogCli.HOG, localHog.absolutePath), resolved)
    }

    @Test
    fun `executes a local npm launcher when Node is absent from the initial PATH`() {
        assumeFalse(System.getProperty("os.name").contains("windows", ignoreCase = true))
        val reactNativeRoot = temporaryFolder.newFolder("project")
        val androidRoot = File(reactNativeRoot, "android").apply { mkdirs() }
        val localHog = createLauncher(reactNativeRoot, hog)
        localHog.writeText("#!/usr/bin/env node\n")
        val home = temporaryFolder.newFolder("home")
        val marker = File(temporaryFolder.root, "node-invoked")
        val node = createExecutable(File(home, ".nvm/versions/node/v22.0.0/bin/node"))
        node.writeText("#!/bin/sh\necho invoked > '${marker.absolutePath}'\n")

        val resolved =
            resolveOnUnix(
                home = home,
                workingDirectory = androidRoot,
                nodeInstallLocations = listOf(node),
            ).executable
        val (_, path) =
            prependExecutableDirectoriesToPath(
                listOfNotNull(
                    resolved,
                    resolveNodeExecutable(emptyMap(), home, isWindows = false, knownInstallLocations = listOf(node)),
                ),
                emptyMap(),
            )
        val process = ProcessBuilder(resolved).apply { environment()["PATH"] = path }.start()

        assertEquals(0, process.waitFor())
        assertTrue(marker.isFile)
    }

    @Test
    fun `falls back to a bare hog when no CLI is found`() {
        val androidRoot = temporaryFolder.newFolder("android")
        createLauncher(androidRoot, hog)
        createLauncher(androidRoot, postHogCli)

        val resolved = resolveOnUnix(workingDirectory = androidRoot, nodeInstallLocations = emptyList())

        assertEquals(ResolvedPostHogCli(PostHogCli.HOG, hog), resolved)
        assertFalse(isPostHogCliInstalled(resolved.executable, emptyMap(), isWindows = false))
    }

    @Test
    fun `keeps an explicitly configured executable`() {
        val customExecutable = createExecutable(temporaryFolder.newFile("custom-posthog-cli")).absolutePath
        val missingExecutable = File(temporaryFolder.root, "missing/hog").absolutePath

        val resolved = resolveOnUnix(configured = customExecutable)

        assertEquals(ResolvedPostHogCli(PostHogCli.POSTHOG_CLI, customExecutable), resolved)
        assertTrue(isPostHogCliInstalled(customExecutable, emptyMap(), isWindows = false))
        assertFalse(isPostHogCliInstalled(missingExecutable, emptyMap(), isWindows = false))
    }

    @Test
    fun `runs a configured executable named hog as hog`() {
        val unixHog = File(temporaryFolder.newFolder("tools"), hog).absolutePath
        val windowsHog = "C:\\Tools\\HOG.EXE"
        val npmShim = "C:\\npm\\hog.cmd"

        val resolved = listOf(unixHog, windowsHog, npmShim).map { resolveOnUnix(configured = it).cli }

        assertEquals(listOf(PostHogCli.HOG, PostHogCli.HOG, PostHogCli.HOG), resolved)
    }

    @Test
    fun `resolves a native hog exe on the Windows PATH`() {
        val pathDirectory = temporaryFolder.newFolder("windows-bin")
        createExecutable(File(pathDirectory, "posthog-cli.exe"))
        val exe = createExecutable(File(pathDirectory, "hog.exe"))

        val resolved = resolveOnWindows(mapOf("Path" to pathDirectory.absolutePath))

        assertEquals(ResolvedPostHogCli(PostHogCli.HOG, exe.absolutePath), resolved)
    }

    @Test
    fun `runs the npm hog shim on the Windows PATH by its platform exe or its full path`() {
        val pathDirectory = temporaryFolder.newFolder("npm-bin")
        val shim = createExecutable(File(pathDirectory, "hog.cmd"))
        val environment = mapOf("Path" to pathDirectory.absolutePath)

        // A bare name would let cmd run a hog.cmd from the working directory first.
        assertEquals(ResolvedPostHogCli(PostHogCli.HOG, shim.absolutePath), resolveOnWindows(environment))

        val nestedExe = createExecutable(File(pathDirectory, "node_modules/hog/node_modules/@posthog/hog-windows-arm64/bin/hog.exe"))
        assertEquals(ResolvedPostHogCli(PostHogCli.HOG, nestedExe.absolutePath), resolveOnWindows(environment))
        val hoistedExe = createExecutable(File(pathDirectory, "node_modules/@posthog/hog-windows-x64/bin/hog.exe"))
        assertEquals(ResolvedPostHogCli(PostHogCli.HOG, hoistedExe.absolutePath), resolveOnWindows(environment))

        val projectBin = temporaryFolder.newFolder("project", "node_modules", ".bin")
        createExecutable(File(projectBin, "hog.cmd"))
        val projectExe = createExecutable(File(projectBin.parentFile, "@posthog/hog-windows-x64/bin/hog.exe"))
        assertEquals(
            ResolvedPostHogCli(PostHogCli.HOG, projectExe.absolutePath),
            resolveOnWindows(mapOf("Path" to projectBin.absolutePath)),
        )

        // Outside node_modules/.bin, the parent folder belongs to no npm installation of the shim.
        val toolsBin = temporaryFolder.newFolder("tools", "bin")
        val toolsShim = createExecutable(File(toolsBin, "hog.cmd"))
        createExecutable(File(toolsBin.parentFile, "@posthog/hog-windows-x64/bin/hog.exe"))
        assertEquals(
            ResolvedPostHogCli(PostHogCli.HOG, toolsShim.absolutePath),
            resolveOnWindows(mapOf("Path" to toolsBin.absolutePath)),
        )

        // A configured bare name runs through cmd, which finds a name that has its extension as it is.
        assertTrue(isPostHogCliInstalled(hog, environment, isWindows = true))
        assertTrue(isPostHogCliInstalled("hog.cmd", environment, isWindows = true))
        assertFalse(isPostHogCliInstalled("hog.exe", environment, isWindows = true))
        assertFalse(isPostHogCliInstalled(hog, mapOf("Path" to temporaryFolder.newFolder("empty").absolutePath), isWindows = true))
    }

    @Test
    fun `falls back to posthog-cli on the Windows PATH when hog is not installed`() {
        val pathDirectory = temporaryFolder.newFolder("npm-bin")
        createExecutable(File(pathDirectory, "posthog-cli.cmd"))

        val resolved = resolveOnWindows(mapOf("Path" to pathDirectory.absolutePath))

        assertEquals(ResolvedPostHogCli(PostHogCli.POSTHOG_CLI, postHogCli), resolved)
    }

    @Test
    fun `finds hog where the Windows install script puts it`() {
        val home = temporaryFolder.newFolder("home")
        val exe = createExecutable(File(home, ".local/bin/hog.exe"))

        val resolved =
            resolvePostHogCli(
                configured = null,
                logger = logger,
                environment = emptyMap(),
                home = home,
                workingDirectory = temporaryFolder.newFolder("android"),
                isWindows = true,
            )

        assertEquals(ResolvedPostHogCli(PostHogCli.HOG, exe.absolutePath), resolved)
    }

    private fun resolveOnUnix(
        configured: String? = null,
        environment: Map<String, String> = emptyMap(),
        home: File = temporaryFolder.newFolder(),
        workingDirectory: File = temporaryFolder.newFolder(),
        installLocations: Map<PostHogCli, List<File>>? = noInstallLocations,
        nodeInstallLocations: List<File>? = null,
    ): ResolvedPostHogCli =
        resolvePostHogCli(
            configured = configured,
            logger = logger,
            environment = environment,
            home = home,
            workingDirectory = workingDirectory,
            isWindows = false,
            installLocations = installLocations,
            nodeInstallLocations = nodeInstallLocations,
        )

    private fun resolveOnWindows(environment: Map<String, String>): ResolvedPostHogCli =
        resolvePostHogCli(
            configured = null,
            logger = logger,
            environment = environment,
            home = temporaryFolder.newFolder(),
            workingDirectory = temporaryFolder.newFolder(),
            isWindows = true,
        )

    private fun createLauncher(
        projectRoot: File,
        name: String,
    ): File = createExecutable(File(projectRoot, "node_modules/.bin/$name"))

    private fun createExecutable(file: File): File {
        file.parentFile.mkdirs()
        file.writeText("#!/bin/sh\n")
        file.setExecutable(true)
        return file
    }
}
