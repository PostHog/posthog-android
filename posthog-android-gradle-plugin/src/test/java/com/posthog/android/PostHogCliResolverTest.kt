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

    @Test
    fun `keeps PATH precedence over a React Native project-local CLI`() {
        val reactNativeRoot = temporaryFolder.newFolder("project")
        val androidRoot = File(reactNativeRoot, "android").apply { mkdirs() }
        createLauncher(reactNativeRoot, "posthog-cli", executable = true)
        val pathDirectory = temporaryFolder.newFolder("global-bin")
        val pathCli = createExecutable(File(pathDirectory, "posthog-cli"))
        createExecutable(File(pathDirectory, "node"))

        val resolved =
            resolvePostHogCliExecutable(
                configured = POSTHOG_CLI_DEFAULT_EXECUTABLE,
                logger = logger,
                environment = mapOf("PATH" to pathDirectory.absolutePath),
                home = temporaryFolder.newFolder("home"),
                workingDirectory = androidRoot,
                isWindows = false,
            )

        assertEquals(pathCli.absolutePath, resolved)
    }

    @Test
    fun `keeps known global install precedence over a project-local CLI`() {
        val androidRoot = temporaryFolder.newFolder("android")
        createLauncher(androidRoot, "posthog-cli", executable = true)
        val home = temporaryFolder.newFolder("home")
        val globalCli = createExecutable(File(home, ".posthog/posthog-cli"))
        createExecutable(File(home, ".nvm/versions/node/v22.0.0/bin/node"))

        val resolved =
            resolvePostHogCliExecutable(
                configured = POSTHOG_CLI_DEFAULT_EXECUTABLE,
                logger = logger,
                environment = emptyMap(),
                home = home,
                workingDirectory = androidRoot,
                isWindows = false,
                cliInstallLocations = listOf(globalCli),
            )

        assertEquals(globalCli.absolutePath, resolved)
    }

    @Test
    fun `finds project-local CLI inside the Gradle root`() {
        val androidRoot = temporaryFolder.newFolder("android")
        val localCli = createLauncher(androidRoot, "posthog-cli", executable = true)
        val home = temporaryFolder.newFolder("home")
        createExecutable(File(home, ".nvm/versions/node/v22.0.0/bin/node"))

        val resolved =
            resolvePostHogCliExecutable(
                configured = POSTHOG_CLI_DEFAULT_EXECUTABLE,
                logger = logger,
                environment = emptyMap(),
                home = home,
                workingDirectory = androidRoot,
                isWindows = false,
                cliInstallLocations = emptyList(),
            )

        assertEquals(localCli.absolutePath, resolved)
    }

    @Test
    fun `executes a local npm launcher when Node is absent from the initial PATH`() {
        assumeFalse(System.getProperty("os.name").contains("windows", ignoreCase = true))
        val reactNativeRoot = temporaryFolder.newFolder("project")
        val androidRoot = File(reactNativeRoot, "android").apply { mkdirs() }
        val localCli = createLauncher(reactNativeRoot, "posthog-cli", executable = true)
        localCli.writeText("#!/usr/bin/env node\n")
        val home = temporaryFolder.newFolder("home")
        val marker = File(temporaryFolder.root, "node-invoked")
        val node = createExecutable(File(home, ".nvm/versions/node/v22.0.0/bin/node"))
        node.writeText("#!/bin/sh\necho invoked > '${marker.absolutePath}'\n")

        val resolved =
            resolvePostHogCliExecutable(
                configured = POSTHOG_CLI_DEFAULT_EXECUTABLE,
                logger = logger,
                environment = emptyMap(),
                home = home,
                workingDirectory = androidRoot,
                isWindows = false,
                cliInstallLocations = emptyList(),
                nodeInstallLocations = listOf(node),
            )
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
    fun `does not resolve a project-local launcher when Node is unavailable`() {
        val androidRoot = temporaryFolder.newFolder("android")
        createLauncher(androidRoot, "posthog-cli", executable = true)
        val home = temporaryFolder.newFolder("home")

        val resolved =
            resolvePostHogCliExecutable(
                configured = POSTHOG_CLI_DEFAULT_EXECUTABLE,
                logger = logger,
                environment = emptyMap(),
                home = home,
                workingDirectory = androidRoot,
                isWindows = false,
                cliInstallLocations = emptyList(),
                nodeInstallLocations = emptyList(),
            )

        assertEquals(POSTHOG_CLI_DEFAULT_EXECUTABLE, resolved)
    }

    @Test
    fun `keeps an explicitly configured executable`() {
        val customExecutable = temporaryFolder.newFile("custom-posthog-cli").absolutePath

        val resolved =
            resolvePostHogCliExecutable(
                configured = customExecutable,
                logger = logger,
                environment = emptyMap(),
                home = temporaryFolder.newFolder("home"),
                workingDirectory = temporaryFolder.newFolder("android"),
                isWindows = false,
            )

        assertEquals(customExecutable, resolved)
    }

    @Test
    fun `resolves a native exe on the Windows PATH`() {
        val pathDirectory = temporaryFolder.newFolder("windows-bin")
        val exe = createExecutable(File(pathDirectory, "posthog-cli.exe"))

        val resolved = resolveOnWindows(mapOf("Path" to pathDirectory.absolutePath))

        assertEquals(exe.absolutePath, resolved)
    }

    @Test
    fun `keeps the bare name on Windows without a native exe on PATH`() {
        val pathDirectory = temporaryFolder.newFolder("npm-bin")
        createExecutable(File(pathDirectory, "posthog-cli.cmd"))
        val environment = mapOf("Path" to pathDirectory.absolutePath)

        val resolved = resolveOnWindows(environment)

        assertEquals(POSTHOG_CLI_DEFAULT_EXECUTABLE, resolved)
        // cmd runs the npm shim by the bare name.
        assertTrue(isPostHogCliInstalled(resolved, environment, isWindows = true))
    }

    @Test
    fun `resolves the npm shim on the Windows PATH to the binary it starts`() {
        val npmPrefix = temporaryFolder.newFolder("npm")
        createExecutable(File(npmPrefix, "posthog-cli.cmd"))
        val exe = createExecutable(File(npmPrefix, "node_modules/@posthog/cli/node_modules/.bin_real/posthog-cli.exe"))

        val resolved = resolveOnWindows(mapOf("Path" to npmPrefix.absolutePath))

        assertEquals(exe.absolutePath, resolved)
    }

    @Test
    fun `resolves a project-local npm shim on Windows to the binary it starts`() {
        val workingDirectory = temporaryFolder.newFolder("app")
        createExecutable(File(workingDirectory, "node_modules/.bin/posthog-cli.cmd"))
        val exe = createExecutable(File(workingDirectory, "node_modules/@posthog/cli/node_modules/.bin_real/posthog-cli.exe"))

        val resolved =
            resolvePostHogCliExecutable(
                configured = POSTHOG_CLI_DEFAULT_EXECUTABLE,
                logger = logger,
                environment = mapOf("Path" to temporaryFolder.newFolder("empty-path").absolutePath),
                home = temporaryFolder.newFolder("home"),
                workingDirectory = workingDirectory,
                isWindows = true,
            )

        assertEquals(exe.absolutePath, resolved)
    }

    @Test
    fun `a bare name on Windows with no CLI on PATH is not installed`() {
        val environment = mapOf("Path" to temporaryFolder.newFolder("empty-bin").absolutePath)

        val resolved = resolveOnWindows(environment)

        assertFalse(isPostHogCliInstalled(resolved, environment, isWindows = true))
    }

    private fun resolveOnWindows(environment: Map<String, String>): String =
        resolvePostHogCliExecutable(
            configured = POSTHOG_CLI_DEFAULT_EXECUTABLE,
            logger = logger,
            environment = environment,
            home = temporaryFolder.newFolder("home"),
            workingDirectory = temporaryFolder.newFolder("android"),
            isWindows = true,
        )

    private fun createLauncher(
        projectRoot: File,
        name: String,
        executable: Boolean,
    ): File {
        val launcher = File(projectRoot, "node_modules/.bin/$name")
        launcher.parentFile.mkdirs()
        launcher.writeText("launcher")
        if (executable) {
            launcher.setExecutable(true)
        }
        return launcher
    }

    @Test
    fun `finds a bare exe or cmd name on the Windows PATH`() {
        val pathDirectory = temporaryFolder.newFolder("windows-bin")
        createExecutable(File(pathDirectory, "posthog-cli.exe"))
        createExecutable(File(pathDirectory, "posthog-cli.cmd"))
        val environment = mapOf("Path" to pathDirectory.absolutePath)

        assertTrue(isPostHogCliInstalled("posthog-cli.exe", environment, isWindows = true))
        assertTrue(isPostHogCliInstalled("posthog-cli.cmd", environment, isWindows = true))
        assertTrue(isPostHogCliInstalled("posthog-cli", environment, isWindows = true))
        assertFalse(isPostHogCliInstalled("posthog-cli.bat", environment, isWindows = true))
    }

    private fun createExecutable(file: File): File = createLauncherFile(file, executable = true)

    private fun createLauncherFile(
        file: File,
        executable: Boolean,
    ): File {
        file.parentFile.mkdirs()
        file.writeText("#!/bin/sh\n")
        if (executable) {
            file.setExecutable(true)
        }
        return file
    }
}
