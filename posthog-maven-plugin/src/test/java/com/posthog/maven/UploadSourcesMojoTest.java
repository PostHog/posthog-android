package com.posthog.maven;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.maven.model.Build;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public class UploadSourcesMojoTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private File basedir;
    private File argsFile;
    private File classes;
    private TestMojo mojo;

    @Before
    public void setUp() throws IOException {
        basedir = temp.newFolder("project");
        argsFile = new File(temp.getRoot(), "cli-args.txt");

        MavenProject project = new MavenProject();
        project.setFile(new File(basedir, "pom.xml"));
        Build build = new Build();
        build.setDirectory(new File(basedir, "target").getAbsolutePath());
        build.setOutputDirectory(new File(basedir, "target/classes").getAbsolutePath());
        project.getModel().setBuild(build);

        mojo = new TestMojo();
        mojo.project = project;
        mojo.environment = Collections.singletonMap("CI", "true");
        mojo.releaseName = "demo-app";
        mojo.releaseVersion = "1.2.3";
        classes = new File(basedir, "target/classes");
    }

    @Test
    public void uploadsExistingSourceRootsAndWritesTheIdIntoTheClasses() throws Exception {
        assumeUnix();
        File java = sourceRoot("src/main/java");
        File kotlin = sourceRoot("src/main/kotlin");
        mojo.project.addCompileSourceRoot(java.getAbsolutePath());
        mojo.project.addCompileSourceRoot(new File(basedir, "src/main/missing").getAbsolutePath());
        mojo.project.addCompileSourceRoot(kotlin.getAbsolutePath());
        mojo.dotenvFile = new File(basedir, ".env");
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();

        mojo.execute();

        assertEquals(
                Arrays.asList(
                        "--dotenv-file",
                        mojo.dotenvFile.getAbsolutePath(),
                        "jvm",
                        "upload",
                        "--source",
                        java.getAbsolutePath(),
                        "--source",
                        kotlin.getAbsolutePath(),
                        "--meta-out",
                        classes.getAbsolutePath(),
                        "--skip-without-credentials",
                        "--release-name",
                        "demo-app",
                        "--release-version",
                        "1.2.3"),
                recordedArgs());
        assertTrue(metaProperties().isFile());
    }

    @Test
    public void kotlinSourceDirsAreUploadedWithTheCompileSourceRoots() throws Exception {
        assumeUnix();
        File java = sourceRoot("src/main/java");
        File kotlin = sourceRoot("src/main/kotlin");
        mojo.project.addCompileSourceRoot(java.getAbsolutePath());
        // The mixed Java and Kotlin setup from the Kotlin docs, which lists both directories.
        Xpp3Dom sourceDirs = new Xpp3Dom("sourceDirs");
        for (String dir : Arrays.asList("src/main/kotlin", java.getAbsolutePath())) {
            Xpp3Dom sourceDir = new Xpp3Dom("sourceDir");
            sourceDir.setValue(dir);
            sourceDirs.addChild(sourceDir);
        }
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        configuration.addChild(sourceDirs);
        PluginExecution compile = new PluginExecution();
        compile.addGoal("compile");
        compile.setConfiguration(configuration);
        Plugin plugin = new Plugin();
        plugin.setGroupId("org.jetbrains.kotlin");
        plugin.setArtifactId("kotlin-maven-plugin");
        plugin.addExecution(compile);
        mojo.project.getBuild().addPlugin(plugin);
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();

        mojo.execute();

        assertEquals(
                Arrays.asList(
                        "--source", java.getAbsolutePath(), "--source", kotlin.getAbsolutePath()),
                recordedArgs().subList(2, 6));
        assertEquals("--meta-out", recordedArgs().get(6));
    }

    @Test
    public void configuredSourceRootsReplaceTheCompileSourceRoots() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        File custom = sourceRoot("custom");
        mojo.sourceRoots = Collections.singletonList(custom);
        mojo.releaseName = " ";
        mojo.releaseVersion = null;
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();

        mojo.execute();

        assertEquals(
                Arrays.asList(
                        "jvm",
                        "upload",
                        "--source",
                        custom.getAbsolutePath(),
                        "--meta-out",
                        classes.getAbsolutePath(),
                        "--skip-without-credentials"),
                recordedArgs());
    }

    @Test
    public void javaSourcesInAnotherEncodingAreUploadedAsUtf8() throws Exception {
        assumeUnix();
        File java = sourceRoot("src/main/java");
        File javaFile = new File(java, "com/acme/Price.java");
        assertTrue(javaFile.getParentFile().mkdirs());
        // 0x80 is the euro sign in windows-1252 and a control character in ISO-8859-1.
        byte[] cp1252 = "package com.acme;\n// 5 \u20ac\nclass Price {}\n".getBytes("windows-1252");
        Files.write(javaFile.toPath(), cp1252);
        File kotlinFile = new File(java, "com/acme/Tax.kt");
        byte[] kotlin = "package com.acme\n// 5 \u20ac\n".getBytes(StandardCharsets.UTF_8);
        Files.write(kotlinFile.toPath(), kotlin);
        mojo.project.addCompileSourceRoot(java.getAbsolutePath());
        // The compiler's own encoding wins over the project property.
        mojo.project.getProperties().setProperty("project.build.sourceEncoding", "ISO-8859-1");
        Xpp3Dom encoding = new Xpp3Dom("encoding");
        encoding.setValue("windows-1252");
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        configuration.addChild(encoding);
        Plugin compiler = new Plugin();
        compiler.setGroupId("org.apache.maven.plugins");
        compiler.setArtifactId("maven-compiler-plugin");
        compiler.setConfiguration(configuration);
        mojo.project.getBuild().addPlugin(compiler);
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();

        mojo.execute();

        File copy = new File(basedir, "target/posthog/utf8-sources/0");
        assertEquals(Arrays.asList("--source", copy.getAbsolutePath()), recordedArgs().subList(2, 4));
        assertEquals(
                "package com.acme;\n// 5 \u20ac\nclass Price {}\n",
                new String(
                        Files.readAllBytes(new File(copy, "com/acme/Price.java").toPath()),
                        StandardCharsets.UTF_8));
        assertArrayEquals(kotlin, Files.readAllBytes(new File(copy, "com/acme/Tax.kt").toPath()));
        assertArrayEquals(cp1252, Files.readAllBytes(javaFile.toPath()));
    }

    @Test
    public void anNpmLauncherRunsWhenNeitherItNorNodeIsOnPath() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        // npm links posthog-cli to a `#!/usr/bin/env node` script next to node, in a directory
        // such as /opt/homebrew/bin that a build started from an IDE may not have on PATH.
        File npmBin = temp.newFolder("npm-bin");
        File node = new File(npmBin, "node");
        Files.write(node.toPath(), "#!/bin/sh\nexec /bin/sh \"$@\"\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(node.setExecutable(true));
        File launcher = new File(npmBin, "posthog-cli");
        String script = new String(Files.readAllBytes(fakeCli(0, true).toPath()), StandardCharsets.UTF_8);
        Files.write(
                launcher.toPath(),
                script.replace("#!/bin/sh", "#!/usr/bin/env node").getBytes(StandardCharsets.UTF_8));
        assertTrue(launcher.setExecutable(true));
        mojo.cliExecutable = launcher.getAbsolutePath();

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void aFailedUploadThatIsNotRequiredWarnsAndShipsNoId() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(3, true).getAbsolutePath();

        mojo.execute();

        assertFalse(metaProperties().exists());
    }

    @Test
    public void aRequiredUploadFailsTheBuildWhenTheCliFails() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(3, false).getAbsolutePath();
        mojo.requireUpload = true;

        try {
            mojo.execute();
            fail("expected a MojoExecutionException");
        } catch (MojoExecutionException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("exited with code 3"));
        }
        assertFalse(metaProperties().exists());
    }

    @Test
    public void skipsOutsideCiAndDeletesTheStaleFile() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();
        mojo.environment = Collections.singletonMap("CI", "false");
        File stale = staleMetaProperties(classes);

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(stale.exists());
    }

    @Test
    public void aRequiredUploadRunsOutsideCi() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();
        mojo.environment = Collections.emptyMap();
        mojo.requireUpload = true;

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void skipsWhenMavenRunsOffline() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();
        mojo.offline = true;

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(metaProperties().exists());
    }

    @Test
    public void skipsALibraryThatAnotherModuleOfTheBuildDependsOn() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();
        MavenProject app = new MavenProject();
        app.setArtifactId("demo-app");
        mojo.dependents = Collections.singletonList(app);

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(metaProperties().exists());

        mojo.requireUpload = true;
        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void uploadsAnApplicationThatNoModuleOfTheBuildDependsOn() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void skipsAProjectWithPomPackaging() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.project.setPackaging("pom");
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();

        mojo.execute();

        assertFalse(argsFile.exists());
    }

    @Test
    public void ciIsDetectedFromTheVariablesCiServicesSet() {
        assertTrue(CiEnvironment.isCi(Collections.singletonMap("CI", "true")));
        assertTrue(CiEnvironment.isCi(Collections.singletonMap("CI", "1")));
        assertTrue(CiEnvironment.isCi(Collections.singletonMap("JENKINS_URL", "https://ci.example.com/")));
        assertTrue(CiEnvironment.isCi(Collections.singletonMap("TF_BUILD", "True")));
        assertFalse(CiEnvironment.isCi(Collections.singletonMap("CI", "false")));
        assertFalse(CiEnvironment.isCi(Collections.singletonMap("CI", "")));
        assertFalse(CiEnvironment.isCi(Collections.<String, String>emptyMap()));
    }

    @Test
    public void skipsWhenTheCliUploadsNothing() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(0, false).getAbsolutePath();

        mojo.execute();

        assertFalse(metaProperties().exists());
    }

    @Test
    public void aRequiredUploadFailsTheBuildWhenTheCliWritesNoFile() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(0, false).getAbsolutePath();
        mojo.requireUpload = true;

        try {
            mojo.execute();
            fail("expected a MojoExecutionException");
        } catch (MojoExecutionException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("did not write"));
        }
        assertFalse(recordedArgs().contains("--skip-without-credentials"));
        assertFalse(metaProperties().exists());
    }

    @Test
    public void skipsWhenTheCliIsMissing() throws Exception {
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = new File(temp.getRoot(), "no-such-posthog-cli").getAbsolutePath();
        File stale = staleMetaProperties(classes);

        mojo.execute();

        assertFalse(stale.exists());
        assertFalse(metaProperties().exists());
    }

    @Test
    public void anOldCliSkipsTheUploadUnlessItIsRequired() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = oldCli().getAbsolutePath();

        mojo.execute();

        assertFalse(metaProperties().exists());

        mojo.requireUpload = true;
        try {
            mojo.execute();
            fail("expected a MojoExecutionException");
        } catch (MojoExecutionException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("too old"));
        }
    }

    @Test
    public void aRequiredUploadFailsWithAnInstallHintWhenTheCliIsMissing() throws Exception {
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = new File(temp.getRoot(), "no-such-posthog-cli").getAbsolutePath();
        mojo.requireUpload = true;

        try {
            mojo.execute();
            fail("expected a MojoExecutionException");
        } catch (MojoExecutionException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("posthog.cliExecutable"));
        }
    }

    @Test
    public void skipRunsNothingAndRemovesAStaleId() throws Exception {
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();
        File stale = staleMetaProperties(classes);
        mojo.skip = true;

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(stale.exists());
    }

    @Test
    public void skipsWhenNoSourceRootExists() throws Exception {
        mojo.project.addCompileSourceRoot(new File(basedir, "src/main/java").getAbsolutePath());
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(metaProperties().exists());
    }

    @Test
    public void resolveUsesTheConfiguredExecutableVerbatim() {
        assertEquals(
                "/custom/posthog-cli",
                PostHogCli.resolve(" /custom/posthog-cli ", env(""), temp.getRoot(), false));
    }

    @Test
    public void resolvePrefersTheDotPosthogInstallOverPath() throws Exception {
        assumeUnix();
        File home = temp.newFolder("home");
        File installed = executable(new File(home, ".posthog/posthog-cli"));
        File pathDir = temp.newFolder("bin");
        executable(new File(pathDir, "posthog-cli"));

        assertEquals(
                installed.getAbsolutePath(),
                PostHogCli.resolve(null, env(pathDir.getAbsolutePath()), home, false));
    }

    @Test
    public void resolveFallsBackToPathThenNothing() throws Exception {
        assumeUnix();
        File home = temp.newFolder("home");
        File pathDir = temp.newFolder("bin");
        File onPath = executable(new File(pathDir, "posthog-cli"));

        assertEquals(
                onPath.getAbsolutePath(),
                PostHogCli.resolve("", env(pathDir.getAbsolutePath()), home, false));
        // A temp home and an empty PATH only leave the machine-wide install locations, so no
        // CLI is expected unless this machine has one installed in one of them.
        String resolved = PostHogCli.resolve(null, env(""), home, false);
        assertTrue(resolved, resolved == null || resolved.startsWith("/"));
    }

    @Test
    public void resolveOnWindowsPrefersTheExeThenTheNpmShim() throws Exception {
        File home = temp.newFolder("home");
        File exeDir = temp.newFolder("exe");
        File exe = executable(new File(exeDir, "posthog-cli.exe"));
        File shimDir = temp.newFolder("shim");
        executable(new File(shimDir, "posthog-cli.cmd"));
        String both = exeDir.getAbsolutePath() + File.pathSeparator + shimDir.getAbsolutePath();

        assertEquals(exe.getAbsolutePath(), PostHogCli.resolve(null, env(both), home, true));
        assertEquals(null, PostHogCli.resolve(null, env(shimDir.getAbsolutePath()), home, true));
        assertEquals(null, PostHogCli.resolve(null, env(""), home, true));

        // The shim starts the binary the npm package installed, so that binary runs instead,
        // without cmd: from a global install, and from a project's node_modules/.bin.
        String binary = "@posthog/cli/node_modules/.bin_real/posthog-cli.exe";
        File globalPrefix = temp.newFolder("npm-global");
        executable(new File(globalPrefix, "posthog-cli.cmd"));
        File globalExe = executable(new File(globalPrefix, "node_modules/" + binary));
        File projectBin = temp.newFolder("project-npm", "node_modules", ".bin");
        executable(new File(projectBin, "posthog-cli.cmd"));
        File projectExe = executable(new File(projectBin.getParentFile(), binary));

        assertEquals(
                globalExe.getAbsolutePath(),
                PostHogCli.resolve(null, env(globalPrefix.getAbsolutePath()), home, true));
        assertEquals(
                projectExe.getAbsolutePath(),
                PostHogCli.resolve(null, env(projectBin.getAbsolutePath()), home, true));
    }

    @Test
    public void cmdUnsafeValuesAreFound() {
        for (String unsafe :
                Arrays.asList(
                        "v1&whoami",
                        "C:\\work\\R&D\\src",
                        "a|b",
                        "a>b",
                        "%PATH%",
                        "!x!",
                        "say \"hi\"",
                        "a^b",
                        "a\nb")) {
            assertEquals(unsafe, PostHogCli.firstUnsafeForCmd(Arrays.asList("--source", unsafe)));
        }
        assertEquals(
                null,
                PostHogCli.firstUnsafeForCmd(
                        Arrays.asList(
                                "posthog-cli",
                                "--source",
                                "C:\\My Projects\\app-1\\src\\main\\java",
                                "--release-version",
                                "1.2.3+build.4",
                                "1.0(5)")));
    }

    @Test
    public void launcherPathPrependsOnlyTheDirectoriesPathLacks() throws Exception {
        assumeUnix();
        File cliDir = temp.newFolder("cli-bin");
        File nodeDir = temp.newFolder("node-bin");
        File node = executable(new File(nodeDir, "node"));
        List<File> nodeLocations = Collections.singletonList(node);
        String cli = new File(cliDir, "posthog-cli").getAbsolutePath();
        String otherDir = temp.newFolder("other-bin").getAbsolutePath();

        assertEquals(
                cliDir.getAbsolutePath()
                        + File.pathSeparator
                        + nodeDir.getAbsolutePath()
                        + File.pathSeparator
                        + otherDir,
                PostHogCli.launcherPath(cli, env(otherDir), temp.getRoot(), false, nodeLocations));
        String both = cliDir.getAbsolutePath() + File.pathSeparator + nodeDir.getAbsolutePath();
        assertEquals(
                null, PostHogCli.launcherPath(cli, env(both), temp.getRoot(), false, nodeLocations));
    }

    @Test
    public void commandLineWrapsABareNameInCmdOnWindows() {
        List<String> args = Arrays.asList("jvm", "upload");

        assertEquals(
                Arrays.asList("cmd", "/c", "posthog-cli", "jvm", "upload"),
                PostHogCli.commandLine("posthog-cli", args, true));
        assertEquals(
                Arrays.asList("C:\\bin\\posthog-cli.exe", "jvm", "upload"),
                PostHogCli.commandLine("C:\\bin\\posthog-cli.exe", args, true));
        assertEquals(
                Arrays.asList("/bin/posthog-cli", "jvm", "upload"),
                PostHogCli.commandLine("/bin/posthog-cli", args, false));
    }

    private File sourceRoot(String relative) {
        File dir = new File(basedir, relative);
        assertTrue(dir.mkdirs());
        return dir;
    }

    private File metaProperties() {
        return new File(classes, "posthog-meta.properties");
    }

    private File staleMetaProperties(File dir) throws IOException {
        assertTrue(dir.isDirectory() || dir.mkdirs());
        File file = new File(dir, "posthog-meta.properties");
        Files.write(file.toPath(), "io.posthog.proguard.mapid=stale\n".getBytes(StandardCharsets.UTF_8));
        return file;
    }

    /**
     * A shell script standing in for posthog-cli. It answers the plugin's help probe like a CLI
     * with jvm upload. Otherwise it records its arguments one per line, writes
     * posthog-meta.properties into the --meta-out directory when asked to, and exits with the
     * given code.
     */
    private File fakeCli(int exitCode, boolean writeMetaProperties) throws IOException {
        String script =
                "#!/bin/sh\n"
                        + "case \" $* \" in *' --help '*) echo '  --skip-without-credentials'; exit 0;; esac\n"
                        + "printf '%s\\n' \"$@\" > '"
                        + argsFile.getAbsolutePath()
                        + "'\n"
                        + "meta=''\n"
                        + "prev=''\n"
                        + "for arg in \"$@\"; do\n"
                        + "  if [ \"$prev\" = '--meta-out' ]; then meta=\"$arg\"; fi\n"
                        + "  prev=\"$arg\"\n"
                        + "done\n"
                        + (writeMetaProperties
                                ? "mkdir -p \"$meta\"\n"
                                        + "printf 'io.posthog.proguard.mapid=fake-id\\n' > \"$meta/posthog-meta.properties\"\n"
                                : "")
                        + "echo fake-id\n"
                        + "exit "
                        + exitCode
                        + "\n";
        File cli = new File(temp.getRoot(), "fake-posthog-cli-" + exitCode + "-" + writeMetaProperties);
        Files.write(cli.toPath(), script.getBytes(StandardCharsets.UTF_8));
        assertTrue(cli.setExecutable(true));
        return cli;
    }

    /** A posthog-cli from before jvm upload, which rejects the subcommand like clap does. */
    private File oldCli() throws IOException {
        String script =
                "#!/bin/sh\n"
                        + "echo \"error: unrecognized subcommand 'jvm'\" >&2\n"
                        + "exit 2\n";
        File cli = new File(temp.getRoot(), "old-posthog-cli");
        Files.write(cli.toPath(), script.getBytes(StandardCharsets.UTF_8));
        assertTrue(cli.setExecutable(true));
        return cli;
    }

    @Test
    public void utf8CopiesSkipTheBuildDirectoryOfAnUnnormalizedRoot() throws Exception {
        File javaDir = sourceRoot("src/main/java/com/acme");
        Files.write(
                new File(javaDir, "App.java").toPath(),
                "package com.acme;\n// caf\u00e9\nclass App {}\n".getBytes(StandardCharsets.ISO_8859_1));
        File generated = sourceRoot("target/generated-sources/annotations/com/acme");
        Files.write(
                new File(generated, "Gen.java").toPath(),
                "package com.acme;\nclass Gen {}\n".getBytes(StandardCharsets.ISO_8859_1));
        File buildDir = new File(basedir, "target");
        File outDir = new File(buildDir, "posthog/utf8-sources");

        for (File root : Arrays.asList(new File(basedir, "."), new File(basedir, "src/.."))) {
            List<File> copies =
                    Utf8Sources.copy(
                            Collections.singletonList(root), StandardCharsets.ISO_8859_1, outDir, buildDir);

            assertFalse(root.toString(), new File(copies.get(0), "target").exists());
            assertEquals(
                    "package com.acme;\n// caf\u00e9\nclass App {}\n",
                    new String(
                            Files.readAllBytes(
                                    new File(copies.get(0), "src/main/java/com/acme/App.java").toPath()),
                            StandardCharsets.UTF_8));
        }
    }

    @Test
    public void additionalSourceRootsAddToTheDefaultRoots() throws Exception {
        assumeUnix();
        File java = sourceRoot("src/main/java");
        File shared = sourceRoot("../shared/src/main/java");
        mojo.project.addCompileSourceRoot(java.getAbsolutePath());
        mojo.additionalSourceRoots = Collections.singletonList(new File(basedir, "../shared/src/main/java"));
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();

        mojo.execute();

        List<String> args = recordedArgs();
        assertTrue(args.toString(), args.contains(java.getAbsolutePath()));
        assertTrue(args.toString(), args.contains(shared.toPath().normalize().toString()));
    }

    @Test
    public void aConfiguredSourceRootThatDoesNotExistFailsOnlyARequiredUpload() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        File typo = new File(basedir, "src/main/jav");
        mojo.additionalSourceRoots = Collections.singletonList(typo);
        mojo.cliExecutable = fakeCli(0, true).getAbsolutePath();

        mojo.execute();

        assertTrue(metaProperties().isFile());
        assertFalse(recordedArgs().contains(typo.getAbsolutePath()));

        mojo.requireUpload = true;
        try {
            mojo.execute();
            fail("expected a MojoExecutionException");
        } catch (MojoExecutionException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(typo + " does not exist"));
        }
    }

    @Test
    public void anUnsetEncodingFallsBackToThePlatformDefault() {
        Charset windows1252 = Charset.forName("windows-1252");

        assertEquals(windows1252, mojo.sourceEncoding(windows1252));
        assertEquals(StandardCharsets.UTF_8, mojo.sourceEncoding(StandardCharsets.UTF_8));

        mojo.project.getProperties().setProperty("project.build.sourceEncoding", "UTF-8");
        assertEquals(StandardCharsets.UTF_8, mojo.sourceEncoding(windows1252));
    }

    @Test
    public void aCliThatCannotStartIsNotReportedAsTooOld() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        File cli = new File(temp.getRoot(), "broken-posthog-cli");
        Files.write(
                cli.toPath(),
                "#!/bin/sh\necho 'env: node: No such file or directory' >&2\nexit 127\n"
                        .getBytes(StandardCharsets.UTF_8));
        assertTrue(cli.setExecutable(true));
        mojo.cliExecutable = cli.getAbsolutePath();
        mojo.requireUpload = true;

        try {
            mojo.execute();
            fail("expected a MojoExecutionException");
        } catch (MojoExecutionException e) {
            assertTrue(
                    e.getMessage(),
                    e.getMessage().contains("exited with code 127: env: node: No such file or directory"));
            assertFalse(e.getMessage(), e.getMessage().contains("too old"));
        }
    }

    @Test
    public void aRelativeCliExecutableResolvesAgainstTheProject() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        File cli = new File(basedir, "tools/posthog-cli");
        assertTrue(cli.getParentFile().mkdirs());
        Files.copy(fakeCli(0, true).toPath(), cli.toPath());
        assertTrue(cli.setExecutable(true));
        mojo.cliExecutable = "tools/posthog-cli";

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void cmdSplitsAPathWithSpacesOnlyNextToAnotherQuotedArgument() {
        String spaced = "C:\\Users\\Jane Doe\\npm\\posthog-cli.cmd";

        assertTrue(
                PostHogCli.cmdSplitsPath(
                        spaced, Arrays.asList("--source", "C:\\Users\\Jane Doe\\src")));
        assertTrue(PostHogCli.cmdSplitsPath(spaced, Arrays.asList("--release-version", "")));
        assertFalse(PostHogCli.cmdSplitsPath(spaced, Arrays.asList("jvm", "upload", "--help")));
        assertFalse(
                PostHogCli.cmdSplitsPath(
                        "C:\\npm\\posthog-cli.cmd",
                        Arrays.asList("--source", "C:\\Users\\Jane Doe\\src")));
    }

    @Test
    public void resolveFindsACliThatNvmInstalledNewestFirst() throws Exception {
        assumeUnix();
        File home = temp.newFolder("home");
        executable(new File(home, ".nvm/versions/node/v18.20.0/bin/posthog-cli"));
        File newest = executable(new File(home, ".nvm/versions/node/v20.11.1/bin/posthog-cli"));

        assertEquals(newest, PostHogCli.nvmBinaries(home, "posthog-cli").get(0));
        Assume.assumeTrue(
                "this machine has posthog-cli in a machine-wide location",
                !new File("/opt/homebrew/bin/posthog-cli").exists()
                        && !new File("/usr/local/bin/posthog-cli").exists());
        assertEquals(newest.getAbsolutePath(), PostHogCli.resolve(null, env(""), home, false));
    }

    @Test
    public void resolveOnWindowsAcceptsAQuotedPathEntry() throws Exception {
        assumeUnix();
        File home = temp.newFolder("home");
        File dir = temp.newFolder("Program Files", "posthog");
        File exe = executable(new File(dir, "posthog-cli.exe"));

        assertEquals(
                exe.getAbsolutePath(),
                PostHogCli.resolve(null, env("\"" + dir.getAbsolutePath() + "\""), home, true));
    }

    @Test
    public void thePluginDescriptorDeclaresTheGoalAsMavenReadsIt() throws Exception {
        String jarPath = System.getProperty("posthog.pluginJar");
        Assume.assumeNotNull(jarPath);
        Document descriptor;
        try (JarFile jar = new JarFile(jarPath)) {
            JarEntry entry = jar.getJarEntry("META-INF/maven/plugin.xml");
            assertNotNull("the jar has no META-INF/maven/plugin.xml", entry);
            descriptor =
                    DocumentBuilderFactory.newInstance()
                            .newDocumentBuilder()
                            .parse(jar.getInputStream(entry));
        }
        Element plugin = descriptor.getDocumentElement();
        assertEquals("com.posthog", childText(plugin, "groupId"));
        assertEquals("posthog-maven-plugin", childText(plugin, "artifactId"));
        assertEquals("posthog", childText(plugin, "goalPrefix"));
        // Maven loads the plugin with nothing but its own jar.
        NodeList dependencies = plugin.getElementsByTagName("dependency");
        assertEquals(0, dependencies.getLength());

        Element mojo = (Element) plugin.getElementsByTagName("mojo").item(0);
        assertEquals("upload-sources", childText(mojo, "goal"));
        assertEquals("process-classes", childText(mojo, "phase"));
        assertEquals("true", childText(mojo, "threadSafe"));

        Element configuration = (Element) mojo.getElementsByTagName("configuration").item(0);
        Map<String, String> expressions = new HashMap<>();
        Map<String, String> defaults = new HashMap<>();
        NodeList values = configuration.getChildNodes();
        for (int i = 0; i < values.getLength(); i++) {
            if (values.item(i) instanceof Element) {
                Element value = (Element) values.item(i);
                expressions.put(value.getNodeName(), value.getTextContent());
                defaults.put(value.getNodeName(), value.getAttribute("default-value"));
            }
        }
        assertEquals("${posthog.skip}", expressions.get("skip"));
        assertEquals("${posthog.requireUpload}", expressions.get("requireUpload"));
        assertEquals("${posthog.cliExecutable}", expressions.get("cliExecutable"));
        assertEquals("${posthog.dotenvFile}", expressions.get("dotenvFile"));
        assertEquals("${posthog.releaseName}", expressions.get("releaseName"));
        assertEquals("${posthog.releaseVersion}", expressions.get("releaseVersion"));
        assertEquals("${project.artifactId}", defaults.get("releaseName"));
        assertEquals("${project}", defaults.get("project"));
        assertEquals("${session}", defaults.get("session"));

        List<String> parameters = new ArrayList<>();
        NodeList names =
                ((Element) mojo.getElementsByTagName("parameters").item(0))
                        .getElementsByTagName("name");
        for (int i = 0; i < names.getLength(); i++) {
            parameters.add(names.item(i).getTextContent());
        }
        assertTrue(
                parameters.toString(),
                parameters.containsAll(Arrays.asList("sourceRoots", "additionalSourceRoots")));
        // The descriptor generator drops anything that looks like an HTML tag, such as
        // {@code <sourceDirs>}, and keeps the empty Javadoc tag.
        assertFalse(
                "a parameter description lost a tag",
                descriptor.getDocumentElement().getTextContent().contains("{@code }"));
    }

    private static String childText(Element parent, String name) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element && children.item(i).getNodeName().equals(name)) {
                return children.item(i).getTextContent().trim();
            }
        }
        return null;
    }

    /** The mojo with its session checks replaced, because every MavenSession constructor is deprecated. */
    private static final class TestMojo extends UploadSourcesMojo {
        boolean offline;
        List<MavenProject> dependents = Collections.emptyList();

        @Override
        boolean isOffline() {
            return offline;
        }

        @Override
        List<MavenProject> dependentModules() {
            return dependents;
        }
    }

    private List<String> recordedArgs() throws IOException {
        return Files.readAllLines(argsFile.toPath(), StandardCharsets.UTF_8);
    }

    private static File executable(File file) throws IOException {
        assertTrue(file.getParentFile().isDirectory() || file.getParentFile().mkdirs());
        Files.write(file.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(file.setExecutable(true));
        return file;
    }

    private static Map<String, String> env(String path) {
        Map<String, String> env = new HashMap<>();
        env.put("PATH", path);
        return env;
    }

    private static void assumeUnix() {
        Assume.assumeFalse(PostHogCli.isWindows());
    }
}
