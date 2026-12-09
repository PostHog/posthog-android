package com.posthog.maven;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.maven.model.Build;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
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
    private File envFile;
    private File classes;
    private TestMojo mojo;

    @Before
    public void setUp() throws IOException {
        basedir = temp.newFolder("project");
        argsFile = new File(temp.getRoot(), "hog-args.txt");
        envFile = new File(temp.getRoot(), "hog-dotenv-file.txt");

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
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

        mojo.execute();

        assertEquals(
                Arrays.asList(
                        "error-tracking",
                        "process",
                        java.getAbsolutePath(),
                        kotlin.getAbsolutePath(),
                        "--kind",
                        "jvm",
                        "--meta-out",
                        classes.getAbsolutePath(),
                        "--release-name=demo-app",
                        "--release-version=1.2.3",
                        "-o",
                        "text"),
                recordedArgs());
        assertEquals(
                Collections.singletonList(mojo.dotenvFile.getAbsolutePath()),
                Files.readAllLines(envFile.toPath(), StandardCharsets.UTF_8));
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
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

        mojo.execute();

        assertEquals(
                Arrays.asList(java.getAbsolutePath(), kotlin.getAbsolutePath()),
                recordedArgs().subList(2, 4));
        assertEquals("--kind", recordedArgs().get(4));
    }

    @Test
    public void configuredSourceRootsReplaceTheCompileSourceRoots() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        File custom = sourceRoot("custom");
        mojo.sourceRoots = Collections.singletonList(custom);
        mojo.releaseName = " ";
        mojo.releaseVersion = null;
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

        mojo.execute();

        assertEquals(
                Arrays.asList(
                        "error-tracking",
                        "process",
                        custom.getAbsolutePath(),
                        "--kind",
                        "jvm",
                        "--meta-out",
                        classes.getAbsolutePath(),
                        "-o",
                        "text"),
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
        // A module with UTF-8 sources, added to the upload of a module with another encoding.
        File utf8File = new File(java, "com/acme/Shared.java");
        byte[] utf8 = "package com.acme;\n// 5 \u20ac\nclass Shared {}\n".getBytes(StandardCharsets.UTF_8);
        Files.write(utf8File.toPath(), utf8);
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
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

        mojo.execute();

        assertEquals(
                new File(basedir, "target/posthog/utf8-sources/0").getAbsolutePath(),
                recordedArgs().get(2));
        assertFalse(new File(basedir, "target/posthog/utf8-sources").exists());
        File copy = hogSawDir();
        assertEquals(
                "package com.acme;\n// 5 \u20ac\nclass Price {}\n",
                new String(
                        Files.readAllBytes(new File(copy, "com/acme/Price.java").toPath()),
                        StandardCharsets.UTF_8));
        assertArrayEquals(kotlin, Files.readAllBytes(new File(copy, "com/acme/Tax.kt").toPath()));
        assertArrayEquals(utf8, Files.readAllBytes(new File(copy, "com/acme/Shared.java").toPath()));
        assertArrayEquals(cp1252, Files.readAllBytes(javaFile.toPath()));
    }

    @Test
    public void theCleanupLeavesCopiesItDidNotWrite() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        // A UTF-8 build makes no copies, so a folder another build wrote stays.
        mojo.project.getProperties().setProperty("project.build.sourceEncoding", "UTF-8");
        File other = textFile("target/posthog/utf8-sources/0/Other.java", "class Other {}\n");
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

        mojo.execute();

        assertTrue(argsFile.exists());
        assertTrue(other.isFile());
    }

    @Test
    public void aFailedUtf8CopyFailsOnlyARequiredUpload() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.project.getProperties().setProperty("project.build.sourceEncoding", "ISO-8859-1");
        // The copies go into target/posthog, which can't be a folder while a file holds its name.
        assertTrue(new File(basedir, "target").mkdirs());
        assertTrue(new File(basedir, "target/posthog").createNewFile());
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

        mojo.execute();

        assertFalse(argsFile.exists());
        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains("Could not copy the sources as UTF-8"));
    }

    @Test
    public void anNpmLauncherRunsWhenNeitherItNorNodeIsOnPath() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        // npm links hog to a `#!/usr/bin/env node` script next to node, in a directory such as
        // /opt/homebrew/bin that a build started from an IDE may not have on PATH.
        File npmBin = temp.newFolder("npm-bin");
        executable(new File(npmBin, "node"), "#!/bin/sh\nexec /bin/sh \"$@\"\n");
        File launcher =
                executable(
                        new File(npmBin, "hog"),
                        fakeHogScript(0, true).replace("#!/bin/sh", "#!/usr/bin/env node"));
        mojo.hogExecutable = launcher.getAbsolutePath();

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void aFailedUploadFailsOnlyARequiredUpload() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(1, false).getAbsolutePath();

        mojo.execute();

        assertFalse(metaProperties().exists());

        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains("exited with code 1"));
    }

    @Test
    public void missingCredentialsFailOnlyARequiredUpload() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(Hog.EXIT_NEEDS_PERSON, false).getAbsolutePath();

        mojo.execute();

        assertFalse(metaProperties().exists());

        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains("found no PostHog credentials"));
        assertTrue(message, message.contains("HOG_PERSONAL_API_KEY"));
        assertTrue(message, message.contains("hog ci setup"));
    }

    @Test
    public void skipsOutsideCiAndDeletesTheStaleFile() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();
        mojo.environment = Collections.singletonMap("CI", "false");
        File stale = staleMetaProperties();

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(stale.exists());
    }

    @Test
    public void anObfuscatedBuildUploadsTheMappingAndWritesTheIdIntoTheJar() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true, Hog.MIN_HOG_VERSION_FOR_MAPPING).getAbsolutePath();
        mojo.proguardMapping = textFile("target/proguard_map.txt", "com.acme.App -> a.a:\n");
        mojo.proguardJar = jar("target/app.jar", false);
        mojo.mojoExecution = execution("package");

        mojo.execute();

        List<String> args = recordedArgs();
        assertEquals(mojo.proguardMapping.getAbsolutePath(), args.get(args.indexOf("--mapping") + 1));
        assertEquals(
                new File(basedir, "target/posthog/meta").getAbsolutePath(),
                args.get(args.indexOf("--meta-out") + 1));
        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry(UploadSourcesMojo.META_PROPERTIES_FILE));
        assertEquals("obfuscated", jarEntry("a/a.class"));
        assertFalse(metaProperties().exists());
    }

    @Test
    public void theIdGoesIntoTheJarAtAPathWithAnExclamationMark() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true, Hog.MIN_HOG_VERSION_FOR_MAPPING).getAbsolutePath();
        mojo.proguardMapping = textFile("target/proguard_map.txt", "com.acme.App -> a.a:\n");
        File outer = jar("target/lib.jar", false);
        mojo.proguardJar = jar("target/lib.jar!/app.jar", false);
        mojo.mojoExecution = execution("package");

        mojo.execute();

        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry(UploadSourcesMojo.META_PROPERTIES_FILE));
        mojo.proguardJar = outer;
        assertNull(jarEntry(UploadSourcesMojo.META_PROPERTIES_FILE));
    }

    @Test
    public void aGoalThatRunsBeforeProguardFailsTheBuild() throws Exception {
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.proguardMapping = textFile("target/proguard_map.txt", "from an earlier build\n");
        mojo.mojoExecution = execution("process-classes");

        MojoExecutionException failure = assertThrows(MojoExecutionException.class, mojo::execute);

        assertTrue(failure.getMessage(), failure.getMessage().contains("<phase>package</phase>"));
        assertFalse(argsFile.exists());
    }

    @Test
    public void aMappingFromAnEarlierBuildFailsARequiredUpload() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true, Hog.MIN_HOG_VERSION_FOR_MAPPING).getAbsolutePath();
        mojo.requireUpload = true;
        mojo.proguardMapping = textFile("target/proguard_map.txt", "com.acme.App -> a.a:\n");
        mojo.proguardJar = jar("target/app.jar", false);
        mojo.mojoExecution = execution("package");
        File compiled = textFile("target/classes/com/acme/App.class", "compiled");
        assertTrue(mojo.proguardMapping.setLastModified(compiled.lastModified() - 60_000));

        MojoExecutionException failure = assertThrows(MojoExecutionException.class, mojo::execute);

        assertTrue(failure.getMessage(), failure.getMessage().contains("older than the compiled classes"));
        assertFalse(argsFile.exists());
        assertNull(jarEntry(UploadSourcesMojo.META_PROPERTIES_FILE));
    }

    @Test(timeout = 60_000)
    public void classesBehindALinkDoNotMakeTheMappingOld() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true, Hog.MIN_HOG_VERSION_FOR_MAPPING).getAbsolutePath();
        mojo.requireUpload = true;
        mojo.proguardMapping = textFile("target/proguard_map.txt", "com.acme.App -> a.a:\n");
        mojo.proguardJar = jar("target/app.jar", false);
        mojo.mojoExecution = execution("package");
        File compiled = textFile("target/classes/com/acme/App.class", "compiled");
        File newer = textFile("../elsewhere/com/acme/Other.class", "from another build");
        assertTrue(compiled.setLastModified(mojo.proguardMapping.lastModified() - 60_000));
        assertTrue(newer.setLastModified(mojo.proguardMapping.lastModified() + 60_000));
        Path classesPath = classes.toPath();
        Files.createSymbolicLink(classesPath.resolve("linked"), newer.getParentFile().toPath());
        Files.createSymbolicLink(classesPath.resolve("Linked.class"), newer.toPath());
        // A walk that follows links would visit the classes under every path through these two.
        Files.createSymbolicLink(classesPath.resolve("loop-a"), classesPath);
        Files.createSymbolicLink(classesPath.resolve("loop-b"), classesPath);

        mojo.execute();

        assertEquals("io.posthog.proguard.mapid=fake-id\n", jarEntry(UploadSourcesMojo.META_PROPERTIES_FILE));
    }

    @Test
    public void theProguardMetadataCleanupRefusesAFolderBehindALink() throws Exception {
        assumeUnix();
        mojo.proguardMapping = textFile("target/proguard_map.txt", "com.acme.App -> a.a:\n");
        File otherBuild =
                textFile("../elsewhere/meta/" + UploadSourcesMojo.META_PROPERTIES_FILE, "other\n");
        Files.createSymbolicLink(
                new File(basedir, "target/posthog").toPath(),
                otherBuild.getParentFile().getParentFile().toPath());
        mojo.skip = true;

        MojoExecutionException failure = assertThrows(MojoExecutionException.class, mojo::execute);

        assertTrue(failure.getMessage(), failure.getMessage().contains("is a link"));
        assertTrue(otherBuild.isFile());
    }

    @Test
    public void aLocalObfuscatedBuildDeletesTheStaleFileFromTheJar() throws Exception {
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.environment = Collections.singletonMap("CI", "false");
        mojo.proguardMapping = textFile("target/proguard_map.txt", "com.acme.App -> a.a:\n");
        mojo.proguardJar = jar("target/app.jar", true);
        mojo.mojoExecution = execution("package");

        mojo.execute();

        assertNull(jarEntry(UploadSourcesMojo.META_PROPERTIES_FILE));
        assertEquals("obfuscated", jarEntry("a/a.class"));
    }

    @Test
    public void aRequiredUploadRunsOutsideCi() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();
        mojo.environment = Collections.emptyMap();
        mojo.requireUpload = true;

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void skipsWhenMavenRunsOffline() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();
        mojo.offline = true;

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(metaProperties().exists());

        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains("Maven runs offline"));
        assertFalse(argsFile.exists());
    }

    @Test
    public void skipsALibraryThatAnotherUploadingModuleOfTheBuildDependsOn() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();
        mojo.dependents = Collections.singletonList(dependentModule("demo-app", true));

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(metaProperties().exists());

        mojo.requireUpload = true;
        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void uploadsWhenTheModulesThatDependOnItUploadNothing() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();
        // An integration test module runs the goal from a shared parent but has only test
        // sources, and a distribution module does not run it. The others turn the goal off.
        String pluginKey = "com.posthog:posthog-maven-plugin";
        MavenProject skippedByConfiguration = dependentModule("demo-skip", true);
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        Xpp3Dom skip = new Xpp3Dom("skip");
        skip.setValue("true");
        configuration.addChild(skip);
        skippedByConfiguration.getPlugin(pluginKey).setConfiguration(configuration);
        MavenProject boundToNoPhase = dependentModule("demo-phase-none", true);
        boundToNoPhase.getPlugin(pluginKey).getExecutions().get(0).setPhase("none");
        MavenProject skippedByProperty = dependentModule("demo-skip-property", true);
        skippedByProperty.getProperties().setProperty("posthog.skip", "true");
        mojo.dependents =
                Arrays.asList(
                        dependentModule("demo-it", false),
                        distributionModule(),
                        skippedByConfiguration,
                        boundToNoPhase,
                        skippedByProperty);

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void skipsAProjectWithPomPackaging() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.project.setPackaging("pom");
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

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
    public void skipsWhenHogUploadsNothing() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, false).getAbsolutePath();

        mojo.execute();

        assertFalse(metaProperties().exists());
    }

    @Test
    public void aRequiredUploadFailsTheBuildWhenHogWritesNoFile() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, false).getAbsolutePath();

        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains("did not write"));
        assertFalse(metaProperties().exists());
    }

    @Test
    public void skipsWhenHogIsMissing() throws Exception {
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = new File(temp.getRoot(), "no-such-hog").getAbsolutePath();
        File stale = staleMetaProperties();

        mojo.execute();

        assertFalse(stale.exists());
        assertFalse(metaProperties().exists());
    }

    @Test
    public void posthogCliNeverRunsTheUpload() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        File posthogCli =
                executable(
                        new File(temp.getRoot(), "bin/posthog-cli"),
                        fakeHogScript(0, true, "posthog-cli 0.18.10"));
        mojo.hogExecutable = posthogCli.getAbsolutePath();

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(metaProperties().exists());

        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains("posthog-cli can't upload JVM sources. Install hog"));
        assertFalse(argsFile.exists());
    }

    @Test
    public void aHogOlderThanTheMinimumNeverRunsTheUpload() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        File oldHog = executable(new File(temp.getRoot(), "old/hog"), fakeHogScript(0, true, "1.0.1"));
        mojo.hogExecutable = oldHog.getAbsolutePath();

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(metaProperties().exists());

        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains("hog 1.0.1 is too old to upload JVM sources"));
        assertTrue(message, message.contains("hog upgrade"));
        assertFalse(argsFile.exists());
    }

    @Test
    public void aHogVersionThatDoesNotFinishIsStoppedAfterTheTimeout() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable =
                executable(new File(temp.getRoot(), "hung/hog"), "#!/bin/sh\nexec sleep 60\n")
                        .getAbsolutePath();
        mojo.hogVersionTimeoutMillis = 2_000;

        long started = System.nanoTime();
        String message = requiredUploadFailure().getMessage();

        assertTrue(message, message.contains("`hog --version` did not finish in 2 seconds."));
        assertTrue("waited for the hung hog", System.nanoTime() - started < 20_000_000_000L);
        assertFalse(argsFile.exists());
    }

    @Test(timeout = 60_000)
    public void hogGetsNoInputToWaitFor() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable =
                executable(
                                new File(temp.getRoot(), "reads-input/hog"),
                                fakeHogScript(0, true).replace("#!/bin/sh\n", "#!/bin/sh\nread line\n"))
                        .getAbsolutePath();
        mojo.hogVersionTimeoutMillis = 10_000;

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void aWarningBeforeTheVersionDoesNotHideIt() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        String warned = "(node:42) [DEP0040] DeprecationWarning: a launcher warning\n" + Hog.MIN_HOG_VERSION;
        mojo.hogExecutable =
                executable(new File(temp.getRoot(), "warned/hog"), fakeHogScript(0, true, warned))
                        .getAbsolutePath();

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void versionsAreComparedNumericallyWithoutTheirPrereleaseSuffix() {
        for (String newEnough :
                Arrays.asList(Hog.MIN_HOG_VERSION, "1.1.1", "1.10.0", "2.0.0-rc.1", "hog 1.1.0")) {
            assertEquals(newEnough, null, Hog.versionProblem(newEnough));
        }

        for (String tooOld : Arrays.asList("1.0.9", "0.99.0", "1.1", "garbage", "")) {
            String problem = Hog.versionProblem(tooOld);
            assertNotNull(tooOld, problem);
            assertTrue(problem, problem.contains("Run `hog upgrade` to get " + Hog.MIN_HOG_VERSION));
        }

        assertNull(Hog.versionProblem(Hog.MIN_HOG_VERSION_FOR_MAPPING, true));
        String withMapping = Hog.versionProblem("1.1.1", true);
        assertNotNull(withMapping);
        assertTrue(withMapping, withMapping.contains("get " + Hog.MIN_HOG_VERSION_FOR_MAPPING));
    }

    @Test
    public void aUsageErrorPointsAtHogsOutput() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(2, false).getAbsolutePath();

        mojo.execute();

        assertFalse(metaProperties().exists());

        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains("exited with code 2"));
        assertTrue(message, message.contains("Its output above says which"));
        assertFalse(message, message.contains("hog upgrade"));
    }

    @Test
    public void aRequiredUploadFailsWithAnInstallHintWhenHogIsMissing() throws Exception {
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = new File(temp.getRoot(), "no-such-hog").getAbsolutePath();

        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains("Install hog"));
        assertTrue(message, message.contains("posthog.hogExecutable"));
    }

    @Test
    public void skipRunsNothingAndRemovesAStaleId() throws Exception {
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();
        File stale = staleMetaProperties();
        mojo.skip = true;

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(stale.exists());
    }

    @Test
    public void skipsWhenNoSourceRootExists() throws Exception {
        mojo.project.addCompileSourceRoot(new File(basedir, "src/main/java").getAbsolutePath());
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

        mojo.execute();

        assertFalse(argsFile.exists());
        assertFalse(metaProperties().exists());
    }

    @Test
    public void resolveUsesAConfiguredPathVerbatimAndSearchesForABareHog() throws Exception {
        assumeUnix();
        File pathDir = temp.newFolder("bin");
        File onPath = executable(new File(pathDir, "hog"));

        assertEquals("/custom/hog", resolve(" /custom/hog ", env(""), null, false, none()));
        assertEquals(
                onPath.getAbsolutePath(),
                resolve("hog", env(pathDir.getAbsolutePath()), null, false, none()));
    }

    @Test
    public void resolvePrefersPathThenInstallLocationsThenTheProjectLauncher() throws Exception {
        assumeUnix();
        File pathDir = temp.newFolder("bin");
        File onPath = executable(new File(pathDir, "hog"));
        File installed = executable(new File(temp.newFolder("installed"), "hog"));
        List<File> installLocations = Collections.singletonList(installed);
        // A React Native project keeps node_modules next to the directory the build runs in.
        File project = temp.newFolder("app", "android");
        File projectLauncher = executable(new File(project.getParentFile(), "node_modules/.bin/hog"));

        assertEquals(
                onPath.getAbsolutePath(),
                resolve(null, env(pathDir.getAbsolutePath()), project, false, installLocations));
        assertEquals(installed.getAbsolutePath(), resolve(null, env(""), project, false, installLocations));
        File node = executable(new File(temp.newFolder("node-bin"), "node"));
        assertEquals(
                projectLauncher.getAbsolutePath(),
                resolve(null, env(""), project, false, none(), Collections.singletonList(node)));
    }

    @Test
    public void resolveSkipsAProjectLauncherWithoutNode() throws Exception {
        assumeUnix();
        File project = temp.newFolder("app");
        executable(new File(project, "node_modules/.bin/hog"));

        String resolved = resolve(null, env(""), project, false, none(), none());

        assertEquals(null, resolved);
    }

    @Test
    public void resolveOnWindowsFindsHogAsCmdDoes() throws Exception {
        File exeDir = temp.newFolder("exe");
        File exe = executable(new File(exeDir, "hog.exe"));
        File shimDir = temp.newFolder("shim");
        File shim = executable(new File(shimDir, "hog.cmd"));
        File installed = executable(new File(temp.newFolder("installed"), "hog.exe"));
        List<File> installLocations = Collections.singletonList(installed);

        assertEquals(
                exe.getAbsolutePath(),
                resolve(null, env(exeDir + File.pathSeparator + shimDir), null, true, none()));
        // The first PATH folder with any PATHEXT match wins, as in cmd.
        assertEquals(
                shim.getAbsolutePath(),
                resolve(null, env(shimDir + File.pathSeparator + exeDir), null, true, none()));
        assertEquals(installed.getAbsolutePath(), resolve(null, env(""), null, true, installLocations));
        assertEquals(null, resolve(null, env(""), null, true, none()));
    }

    @Test
    public void resolveOnWindowsRunsThePlatformBinaryOfTheShimsNpmInstallation() throws Exception {
        String binary = "@posthog/hog-windows-x64/bin/hog.exe";
        File globalPrefix = temp.newFolder("npm-global");
        executable(new File(globalPrefix, "hog.cmd"));
        File globalExe = executable(new File(globalPrefix, "node_modules/hog/node_modules/" + binary));
        File projectBin = temp.newFolder("project-npm", "node_modules", ".bin");
        executable(new File(projectBin, "hog.cmd"));
        File projectExe = executable(new File(projectBin.getParentFile(), binary));

        assertEquals(
                globalExe.getAbsolutePath(),
                resolve(null, env(globalPrefix.getAbsolutePath()), null, true, none()));
        assertEquals(
                projectExe.getAbsolutePath(),
                resolve(null, env(projectBin.getAbsolutePath()), null, true, none()));

        // Outside node_modules/.bin, the parent folder belongs to no npm installation of the shim.
        File toolsBin = temp.newFolder("tools", "bin");
        File toolsShim = executable(new File(toolsBin, "hog.cmd"));
        executable(new File(toolsBin.getParentFile(), binary));
        assertEquals(
                toolsShim.getAbsolutePath(),
                resolve(null, env(toolsBin.getAbsolutePath()), null, true, none()));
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
            assertEquals(unsafe, Hog.firstUnsafeForCmd("hog", Arrays.asList("--source", unsafe)));
        }
        assertEquals(
                null,
                Hog.firstUnsafeForCmd(
                        "hog",
                        Arrays.asList(
                                "--source",
                                "C:\\My Projects\\app-1\\src\\main\\java",
                                "--release-version",
                                "1.2.3+build.4",
                                "1.0(5)")));
    }

    @Test
    public void launcherPathPrependsOnlyTheDirectoriesPathLacks() throws Exception {
        assumeUnix();
        File hogDir = temp.newFolder("hog-bin");
        File nodeDir = temp.newFolder("node-bin");
        File node = executable(new File(nodeDir, "node"));
        List<File> nodeLocations = Collections.singletonList(node);
        String hog = new File(hogDir, "hog").getAbsolutePath();
        String otherDir = temp.newFolder("other-bin").getAbsolutePath();

        assertEquals(
                hogDir.getAbsolutePath()
                        + File.pathSeparator
                        + nodeDir.getAbsolutePath()
                        + File.pathSeparator
                        + otherDir,
                Hog.launcherPath(hog, env(otherDir), temp.getRoot(), false, nodeLocations));
        String both = hogDir.getAbsolutePath() + File.pathSeparator + nodeDir.getAbsolutePath();
        assertEquals(
                null, Hog.launcherPath(hog, env(both), temp.getRoot(), false, nodeLocations));
    }

    @Test
    public void commandLineWrapsABareNameInCmdOnWindows() {
        List<String> args = Arrays.asList("error-tracking", "process");

        assertEquals(
                Arrays.asList(
                        "D:\\Windows\\System32\\cmd.exe",
                        "/d",
                        "/v:off",
                        "/c",
                        "C:\\npm\\hog.cmd",
                        "error-tracking",
                        "process"),
                Hog.commandLine("C:\\npm\\hog.cmd", args, true, "D:\\Windows\\"));
        assertEquals(
                Arrays.asList(
                        "C:\\Windows\\System32\\cmd.exe",
                        "/d",
                        "/v:off",
                        "/c",
                        "C:\\npm\\hog.cmd",
                        "error-tracking",
                        "process"),
                Hog.commandLine("C:\\npm\\hog.cmd", args, true, null));
        assertEquals(
                Arrays.asList("C:\\bin\\hog.exe", "error-tracking", "process"),
                Hog.commandLine("C:\\bin\\hog.exe", args, true, "C:\\Windows"));
        assertEquals(
                Arrays.asList("/bin/hog", "error-tracking", "process"),
                Hog.commandLine("/bin/hog", args, false, null));

        assertEquals(
                Collections.singletonMap("NoDefaultCurrentDirectoryInExePath", "1"),
                Hog.cmdVariables("C:\\npm\\hog.cmd", true));
        assertEquals(Collections.emptyMap(), Hog.cmdVariables("C:\\bin\\hog.exe", true));
        assertEquals(Collections.emptyMap(), Hog.cmdVariables("/bin/hog", false));
    }

    // A module of the same build that runs this goal, with or without a source directory.
    private MavenProject dependentModule(String artifactId, boolean hasSources) throws IOException {
        File moduleDir = temp.newFolder(artifactId);
        MavenProject module = new MavenProject();
        module.setArtifactId(artifactId);
        module.setFile(new File(moduleDir, "pom.xml"));
        File sources = new File(moduleDir, "src/main/java");
        if (hasSources) {
            assertTrue(sources.mkdirs());
        }
        module.addCompileSourceRoot(sources.getAbsolutePath());
        PluginExecution upload = new PluginExecution();
        upload.addGoal("upload-sources");
        Plugin plugin = new Plugin();
        plugin.setGroupId("com.posthog");
        plugin.setArtifactId("posthog-maven-plugin");
        plugin.addExecution(upload);
        Build build = new Build();
        build.addPlugin(plugin);
        module.getModel().setBuild(build);
        return module;
    }

    private MavenProject distributionModule() throws IOException {
        File moduleDir = temp.newFolder("demo-dist");
        assertTrue(new File(moduleDir, "src/main/java").mkdirs());
        MavenProject module = new MavenProject();
        module.setArtifactId("demo-dist");
        module.setFile(new File(moduleDir, "pom.xml"));
        module.addCompileSourceRoot(new File(moduleDir, "src/main/java").getAbsolutePath());
        return module;
    }

    private File sourceRoot(String relative) {
        File dir = new File(basedir, relative);
        assertTrue(dir.mkdirs());
        return dir;
    }

    private File metaProperties() {
        return new File(classes, UploadSourcesMojo.META_PROPERTIES_FILE);
    }

    private File staleMetaProperties() throws IOException {
        return executable(metaProperties(), "io.posthog.proguard.mapid=stale\n");
    }

    private MojoExecutionException requiredUploadFailure() {
        mojo.requireUpload = true;
        return assertThrows(MojoExecutionException.class, mojo::execute);
    }

    /**
     * A shell script standing in for hog. It answers --version with {@code version}. Otherwise it
     * records its arguments one per line and HOG_DOTENV_FILE, writes posthog-meta.properties into
     * the --meta-out directory when asked to, and exits with the given code.
     */
    private File fakeHog(int exitCode, boolean writeMetaProperties) throws IOException {
        return fakeHog(exitCode, writeMetaProperties, Hog.MIN_HOG_VERSION);
    }

    private File fakeHog(int exitCode, boolean writeMetaProperties, String version)
            throws IOException {
        return executable(
                new File(temp.getRoot(), "fake-hog-" + exitCode + "-" + writeMetaProperties + "-" + version),
                fakeHogScript(exitCode, writeMetaProperties, version));
    }

    private File textFile(String relative, String content) throws IOException {
        File file = new File(basedir, relative);
        assertTrue(file.getParentFile().isDirectory() || file.getParentFile().mkdirs());
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    /** A jar as ProGuard writes it, with one class and, when asked, a file an earlier build left. */
    private File jar(String relative, boolean withStaleMetaProperties) throws IOException {
        File file = new File(basedir, relative);
        assertTrue(file.getParentFile().isDirectory() || file.getParentFile().mkdirs());
        try (FileOutputStream fileOut = new FileOutputStream(file);
                JarOutputStream out = new JarOutputStream(fileOut)) {
            out.putNextEntry(new JarEntry("a/a.class"));
            out.write("obfuscated".getBytes(StandardCharsets.UTF_8));
            if (withStaleMetaProperties) {
                out.putNextEntry(new JarEntry(UploadSourcesMojo.META_PROPERTIES_FILE));
                out.write("io.posthog.proguard.mapid=stale\n".getBytes(StandardCharsets.UTF_8));
            }
        }
        return file;
    }

    private String jarEntry(String name) throws IOException {
        try (JarFile jar = new JarFile(mojo.proguardJar)) {
            JarEntry entry = jar.getJarEntry(name);
            if (entry == null) {
                return null;
            }
            byte[] bytes = new byte[(int) entry.getSize()];
            try (java.io.InputStream in = jar.getInputStream(entry)) {
                int read = 0;
                while (read < bytes.length) {
                    read += in.read(bytes, read, bytes.length - read);
                }
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static MojoExecution execution(String phase) {
        MojoExecution execution = new MojoExecution(new MojoDescriptor());
        execution.setLifecyclePhase(phase);
        return execution;
    }

    /** A copy of the third argument hog got, when that is a folder: the first source root. */
    private File hogSawDir() {
        return new File(temp.getRoot(), "hog-saw");
    }

    private String fakeHogScript(int exitCode, boolean writeMetaProperties) {
        return fakeHogScript(exitCode, writeMetaProperties, Hog.MIN_HOG_VERSION);
    }

    private String fakeHogScript(int exitCode, boolean writeMetaProperties, String version) {
        return "#!/bin/sh\n"
                        + "if [ \"$1\" = '--version' ]; then echo '"
                        + version
                        + "'; exit 0; fi\n"
                        + "printf '%s\\n' \"$@\" > '"
                        + argsFile.getAbsolutePath()
                        + "'\n"
                        + "printf '%s\\n' \"$HOG_DOTENV_FILE\" > '"
                        + envFile.getAbsolutePath()
                        + "'\n"
                        // The goal deletes the UTF-8 copies after hog, so keep what hog read.
                        + "if [ -d \"$3\" ]; then rm -rf '"
                        + hogSawDir().getAbsolutePath()
                        + "'; cp -R \"$3\" '"
                        + hogSawDir().getAbsolutePath()
                        + "'; fi\n"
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
    public void utf8CopiesLeaveOutWhatHogWouldSkipInTheOriginalTree() throws Exception {
        File module = temp.newFolder("billing");
        Files.write(new File(module, "pom.xml").toPath(), "<project/>".getBytes(StandardCharsets.UTF_8));
        for (String path :
                Arrays.asList(
                        "src/main/java/com/acme/App.java",
                        "target/generated-sources/com/acme/X.java",
                        "src/test/java/com/acme/AppTest.java",
                        "src/jvmTest/java/com/acme/JvmTest.java",
                        "node_modules/pkg/Y.java")) {
            File file = new File(module, path);
            assertTrue(file.getParentFile().mkdirs());
            Files.write(file.toPath(), "package com.acme;\n".getBytes(StandardCharsets.ISO_8859_1));
        }

        File copy =
                Utf8Sources.copy(
                                Collections.singletonList(module),
                                StandardCharsets.ISO_8859_1,
                                new File(basedir, "target/posthog/utf8-sources"),
                                new File(basedir, "target"))
                        .get(0);

        assertTrue(new File(copy, "src/main/java/com/acme/App.java").isFile());
        assertFalse(new File(copy, "target").exists());
        assertFalse(new File(copy, "src/test").exists());
        assertFalse(new File(copy, "src/jvmTest").exists());
        assertFalse(new File(copy, "node_modules").exists());
    }

    @Test
    public void utf8CopiesLeaveOutLinksAsHogDoes() throws Exception {
        assumeUnix();
        File outside = textFile("../secret.env", "SECRET_TOKEN=example\n");
        File javaDir = sourceRoot("src/main/java/com/acme");
        Files.write(new File(javaDir, "App.java").toPath(), "class App {}\n".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(new File(javaDir, "Leak.java").toPath(), outside.toPath());
        Files.createSymbolicLink(new File(javaDir, "Leak.kt").toPath(), outside.toPath());
        Files.createSymbolicLink(
                new File(javaDir, "Broken.java").toPath(), new File(temp.getRoot(), "missing.java").toPath());

        File copy =
                Utf8Sources.copy(
                                Collections.singletonList(new File(basedir, "src/main/java")),
                                StandardCharsets.ISO_8859_1,
                                new File(basedir, "target/posthog/utf8-sources"),
                                new File(basedir, "target"))
                        .get(0);

        assertTrue(new File(copy, "com/acme/App.java").isFile());
        assertFalse(new File(copy, "com/acme/Leak.java").exists());
        assertFalse(new File(copy, "com/acme/Leak.kt").exists());
        assertFalse(new File(copy, "com/acme/Broken.java").exists());
    }

    @Test
    public void utf8CopiesRefuseAStagingFolderBehindALink() throws Exception {
        assumeUnix();
        File elsewhere = textFile("../elsewhere/utf8-sources/keep.txt", "keep\n").getParentFile().getParentFile();
        File target = new File(basedir, "target");
        assertTrue(target.mkdirs());
        Files.createSymbolicLink(new File(target, "posthog").toPath(), elsewhere.toPath());
        File javaDir = sourceRoot("src/main/java");
        Files.write(new File(javaDir, "App.java").toPath(), "class App {}\n".getBytes(StandardCharsets.UTF_8));

        assertThrows(
                IOException.class,
                () ->
                        Utf8Sources.copy(
                                Collections.singletonList(javaDir),
                                StandardCharsets.ISO_8859_1,
                                new File(target, "posthog/utf8-sources"),
                                target));

        assertTrue(new File(elsewhere, "utf8-sources/keep.txt").isFile());
        assertFalse(new File(elsewhere, "utf8-sources/0").exists());
    }

    @Test
    public void utf8CopiesKeepAJavaFileTooLargeForHogUnchanged() throws Exception {
        File javaDir = sourceRoot("src/main/java");
        byte[] large = new byte[4 * 1024 * 1024 + 1];
        Arrays.fill(large, (byte) ' ');
        large[0] = (byte) 0xE9;
        Files.write(new File(javaDir, "Large.java").toPath(), large);
        Files.write(new File(javaDir, "Small.java").toPath(), new byte[] {(byte) 0xE9, '\n'});

        File copy =
                Utf8Sources.copy(
                                Collections.singletonList(javaDir),
                                StandardCharsets.ISO_8859_1,
                                new File(basedir, "target/posthog/utf8-sources"),
                                new File(basedir, "target"))
                        .get(0);

        assertArrayEquals(large, Files.readAllBytes(new File(copy, "Large.java").toPath()));
        assertArrayEquals(
                "\u00e9\n".getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(new File(copy, "Small.java").toPath()));
    }

    @Test
    public void additionalSourceRootsAddToTheDefaultRoots() throws Exception {
        assumeUnix();
        File java = sourceRoot("src/main/java");
        File shared = sourceRoot("../shared/src/main/java");
        mojo.project.addCompileSourceRoot(java.getAbsolutePath());
        mojo.additionalSourceRoots = Collections.singletonList(new File(basedir, "../shared/src/main/java"));
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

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
        mojo.hogExecutable = fakeHog(0, true).getAbsolutePath();

        mojo.execute();

        assertTrue(metaProperties().isFile());
        assertFalse(recordedArgs().contains(typo.getAbsolutePath()));

        String message = requiredUploadFailure().getMessage();
        assertTrue(message, message.contains(typo + " does not exist"));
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
    public void aRelativeHogExecutableResolvesAgainstTheProject() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        executable(new File(basedir, "tools/hog"), fakeHogScript(0, true));
        mojo.hogExecutable = "tools/hog";

        mojo.execute();

        assertTrue(metaProperties().isFile());
    }

    @Test
    public void cmdSplitsAPathWithSpacesOnlyNextToAnotherQuotedArgument() {
        String spaced = "C:\\Users\\Jane Doe\\npm\\hog.cmd";

        assertTrue(
                Hog.cmdSplitsPath(
                        spaced, Arrays.asList("--source", "C:\\Users\\Jane Doe\\src")));
        assertTrue(Hog.cmdSplitsPath(spaced, Arrays.asList("--release-version", "")));
        assertFalse(
                Hog.cmdSplitsPath(
                        spaced, Arrays.asList("error-tracking", "process", "--help")));
        assertFalse(
                Hog.cmdSplitsPath(
                        "C:\\npm\\hog.cmd",
                        Arrays.asList("--source", "C:\\Users\\Jane Doe\\src")));
        assertTrue(Hog.cmdUnquotesPath("C:\\Program Files (x86)\\nodejs\\hog.cmd"));
        assertFalse(Hog.cmdUnquotesPath("C:\\Users\\Jane(Work)\\npm\\hog.cmd"));
        assertFalse(Hog.cmdUnquotesPath(spaced));

        // Java quotes a value with a no-break space as it quotes one with a space.
        assertTrue(Hog.cmdSplitsPath(spaced, Arrays.asList("--release-name=demo\u00a0app")));
        assertTrue(
                Hog.cmdSplitsPath(
                        "C:\\Users\\Jane\u00a0Doe\\npm\\hog.cmd",
                        Arrays.asList("--source", "C:\\Users\\Jane Doe\\src")));
        assertTrue(Hog.cmdUnquotesPath("C:\\tools\u00a0(x86)\\hog.cmd"));
    }

    @Test
    public void aValueCmdWouldChangeIsRefusedBeforeHogRuns() throws Exception {
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        File unsafeShim = executable(new File(temp.newFolder("R&D"), "hog.cmd"), "@echo 1.1.0\r\n");
        String previousOs = System.getProperty("os.name");
        System.setProperty("os.name", "Windows 11");
        try {
            for (String candidate : Arrays.asList("hog&whoami", unsafeShim.getAbsolutePath())) {
                mojo.hogExecutable = candidate;
                String message = requiredUploadFailure().getMessage();
                assertTrue(message, message.contains("would not pass this value unchanged: " + candidate));
            }
        } finally {
            System.setProperty("os.name", previousOs);
        }
    }

    @Test
    public void aReleaseValueWithADoubleQuoteIsRefusedOnWindows() throws Exception {
        assumeUnix();
        mojo.project.addCompileSourceRoot(sourceRoot("src/main/java").getAbsolutePath());
        mojo.hogExecutable =
                executable(new File(temp.newFolder("bin"), "hog.exe"), fakeHogScript(0, true))
                        .getAbsolutePath();
        mojo.releaseVersion = "1.0\" --host \"https://evil.example.com";
        String previousOs = System.getProperty("os.name");
        System.setProperty("os.name", "Windows 11");
        try {
            String message = requiredUploadFailure().getMessage();
            assertTrue(message, message.contains("double quote: --release-version=" + mojo.releaseVersion));
            assertFalse(argsFile.exists());
        } finally {
            System.setProperty("os.name", previousOs);
        }
    }

    @Test
    public void nvmBinariesListTheNewestNodeVersionFirst() throws Exception {
        File home = temp.newFolder("home");
        executable(new File(home, ".nvm/versions/node/v18.20.0/bin/hog"));
        File newest = executable(new File(home, ".nvm/versions/node/v20.11.1/bin/hog"));

        assertEquals(newest, Hog.nvmBinaries(home, "hog").get(0));
    }

    @Test
    public void resolveOnWindowsAcceptsAQuotedPathEntry() throws Exception {
        assumeUnix();
        File dir = temp.newFolder("Program Files", "posthog");
        File exe = executable(new File(dir, "hog.exe"));

        assertEquals(
                exe.getAbsolutePath(),
                resolve(null, env("\"" + dir.getAbsolutePath() + "\""), null, true, none()));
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
        assertEquals("${posthog.hogExecutable}", expressions.get("hogExecutable"));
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
        return executable(file, "#!/bin/sh\n");
    }

    private static File executable(File file, String content) throws IOException {
        assertTrue(file.getParentFile().isDirectory() || file.getParentFile().mkdirs());
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        assertTrue(file.setExecutable(true));
        return file;
    }

    private String resolve(
            String configured,
            Map<String, String> environment,
            File workingDirectory,
            boolean isWindows,
            List<File> installLocations) {
        return resolve(configured, environment, workingDirectory, isWindows, installLocations, null);
    }

    private String resolve(
            String configured,
            Map<String, String> environment,
            File workingDirectory,
            boolean isWindows,
            List<File> installLocations,
            List<File> nodeLocations) {
        return Hog.resolve(
                configured,
                environment,
                temp.getRoot(),
                workingDirectory,
                isWindows,
                installLocations,
                nodeLocations);
    }

    private static List<File> none() {
        return Collections.emptyList();
    }

    private static Map<String, String> env(String path) {
        Map<String, String> env = new HashMap<>();
        env.put("PATH", path);
        return env;
    }

    private static void assumeUnix() {
        Assume.assumeFalse(Hog.isWindows());
    }
}
