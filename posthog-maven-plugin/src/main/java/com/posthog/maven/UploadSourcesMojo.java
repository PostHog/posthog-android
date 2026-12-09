package com.posthog.maven;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.ProjectDependencyGraph;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * Uploads the project's sources to PostHog, so error tracking can show source code on the frames
 * of exceptions this build throws. Writes the id they were uploaded under, and the id of the
 * build's release, into {@code posthog-meta.properties}. The PostHog server SDK reads that file at
 * startup, sends the first id on every exception frame, and sends the release id with every
 * exception.
 *
 * <p>Runs {@code hog error-tracking process --kind jvm} after compilation, so the upload includes the
 * sources that annotation processors generate. The file goes into the classes directory, never into
 * {@code src}, so every build carries the id of the sources it compiled.
 *
 * <p>Unless {@code requireUpload} is set, only a CI build of an application module uploads, and a
 * problem with the upload never fails the build.
 *
 * <p>For a build that ProGuard obfuscates, {@code proguardMapping} names the mapping. The goal then
 * runs in the {@code package} phase after ProGuard, uploads the mapping with the sources, and writes
 * the file into {@code proguardJar}, the jar ProGuard wrote.
 */
@Mojo(name = "upload-sources", defaultPhase = LifecyclePhase.PROCESS_CLASSES, threadSafe = true)
public class UploadSourcesMojo extends AbstractMojo {
    static final String META_PROPERTIES_FILE = "posthog-meta.properties";

    // How long hog --version may run. hog answers at once, so only a hung launcher reaches it.
    private static final long HOG_VERSION_TIMEOUT_MILLIS = 30_000;

    // How long to wait for the rest of the output after hog exits. A process that hog started can
    // keep the output open after hog itself exits.
    private static final long HOG_VERSION_OUTPUT_WAIT_MILLIS = 5_000;

    private static final String PLUGIN_KEY = "com.posthog:posthog-maven-plugin";
    private static final String GOAL = "upload-sources";
    private static final String KOTLIN_MAVEN_PLUGIN = "org.jetbrains.kotlin:kotlin-maven-plugin";
    private static final String COMPILER_PLUGIN = "org.apache.maven.plugins:maven-compiler-plugin";

    // The phases from the one ProGuard runs in to the last one before install copies the jar.
    private static final Set<String> PHASES_AFTER_PROGUARD =
            new LinkedHashSet<>(
                    Arrays.asList(
                            "package",
                            "pre-integration-test",
                            "integration-test",
                            "post-integration-test",
                            "verify"));

    private static final String UNIX_INSTALL_HINT =
            " Install hog: curl -fsSL https://releases.posthog.com/hog/install.sh | sh, brew install"
                    + " posthog/tap/hog, or npm install -g hog. Or set posthog.hogExecutable.";
    private static final String WINDOWS_INSTALL_HINT =
            " Install hog: irm https://releases.posthog.com/hog/install.ps1 | iex, or npm install -g"
                    + " hog. Or set posthog.hogExecutable.";

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true)
    MavenSession session;

    @Parameter(defaultValue = "${mojoExecution}", readonly = true)
    MojoExecution mojoExecution;

    /** The environment the build runs in. Tests replace it. */
    Map<String, String> environment = System.getenv();

    /** How long hog --version may run before the goal gives up. Tests shorten it. */
    long hogVersionTimeoutMillis = HOG_VERSION_TIMEOUT_MILLIS;

    /** Skips the upload. The build then ships no id, so its exceptions show no source code. */
    @Parameter(property = "posthog.skip", defaultValue = "false")
    boolean skip;

    /**
     * Makes the upload required. By default only a CI build of an application module uploads, so
     * local builds do not upload work in progress or need the network. When hog or PostHog
     * credentials are missing, or the upload fails, the plugin warns and the build goes on without
     * an id. With this set, every build uploads, also outside CI, and each of those problems fails
     * the build. Set it in the build that deploys the application, for example in a Dockerfile,
     * so that it never ships a build whose exceptions show no source code.
     */
    @Parameter(property = "posthog.requireUpload", defaultValue = "false")
    boolean requireUpload;

    /**
     * Path to hog. When unset, or set to {@code hog}, the plugin looks on PATH, then in common
     * install locations, then in the project's {@code node_modules/.bin}.
     */
    @Parameter(property = "posthog.hogExecutable")
    String hogExecutable;

    /**
     * A dotenv file hog reads its credentials from ({@code HOG_PERSONAL_API_KEY}, {@code
     * HOG_PROJECT_ID}, {@code HOG_HOST}), passed to hog as {@code HOG_DOTENV_FILE}. Without one,
     * hog reads the environment, the CI job's OIDC token, and the login saved by {@code hog auth
     * login}.
     */
    @Parameter(property = "posthog.dotenvFile")
    File dotenvFile;

    /** The release the build belongs to. Exceptions from the build report it. */
    @Parameter(property = "posthog.releaseName", defaultValue = "${project.artifactId}")
    String releaseName;

    /**
     * The version of that release. When unset, hog uses the current git commit, from the
     * repository or from the CI environment, so every deployed commit is its own release. A
     * project version such as {@code 0.0.1-SNAPSHOT} often stays the same across deploys. A build
     * with no git commit and no version has no release, so its exceptions report none.
     */
    @Parameter(property = "posthog.releaseVersion")
    String releaseVersion;

    // Whether this run wrote UTF-8 copies, so that the cleanup never deletes copies that another
    // build wrote into the same folder.
    private boolean madeUtf8Copies;

    /**
     * The source directories to upload. Defaults to the project's compile source roots and the
     * source directories that kotlin-maven-plugin compiles. Setting it replaces those defaults.
     */
    @Parameter
    List<File> sourceRoots;

    /**
     * More source directories to upload with {@code sourceRoots}, for example those of the other
     * modules of a multi-module build. The SDK sends one id per application, so code from another
     * module shows source code only when its sources are part of this upload.
     */
    @Parameter
    List<File> additionalSourceRoots;

    /**
     * The ProGuard or R8 mapping of an obfuscated build, as {@code -printmapping} writes it, such
     * as {@code ${project.build.directory}/proguard_map.txt} from proguard-maven-plugin. hog uploads
     * it with the sources, so PostHog deobfuscates each frame before it shows its code. The goal
     * then writes {@code posthog-meta.properties} into {@code proguardJar}, so bind it to the
     * {@code package} phase and declare this plugin after the plugin that runs ProGuard.
     */
    @Parameter(property = "posthog.proguardMapping")
    File proguardMapping;

    /**
     * The jar ProGuard writes, which gets {@code posthog-meta.properties} when {@code
     * proguardMapping} is set. Defaults to the project's jar, which proguard-maven-plugin replaces
     * when its {@code outjar} is not set.
     */
    @Parameter(
            property = "posthog.proguardJar",
            defaultValue = "${project.build.directory}/${project.build.finalName}.jar")
    File proguardJar;

    @Override
    public void execute() throws MojoExecutionException {
        // A file left by an earlier build would point this build's exceptions at that build's
        // sources. hog removes it whenever it runs, and this covers the builds that never start
        // hog.
        deleteStaleMetaProperties();

        if (skip) {
            getLog().info("Skipping the PostHog source upload (posthog.skip is true)");
            return;
        }

        if ("pom".equals(project.getPackaging())) {
            getLog().info("Skipping the PostHog source upload: the project has pom packaging");
            return;
        }
        if (proguardMapping != null) {
            // Before ProGuard, the mapping is missing or from an earlier build, and ProGuard would
            // replace the jar the file went into.
            String phase = mojoExecution == null ? null : mojoExecution.getLifecyclePhase();
            if (phase != null && !PHASES_AFTER_PROGUARD.contains(phase)) {
                throw new MojoExecutionException(
                        "posthog.proguardMapping is set, so the upload-sources goal must run after"
                                + " ProGuard, and it runs in the "
                                + phase
                                + " phase. Add <phase>package</phase> to its execution, and declare"
                                + " posthog-maven-plugin after the plugin that runs ProGuard.");
            }
            deleteMetaPropertiesFromJar();
        }
        if (isOffline()) {
            if (requireUpload) {
                throw new MojoExecutionException(
                        "Maven runs offline, so the required PostHog source upload can't run."
                                + " Run the build without -o.");
            }
            getLog().info("Skipping the PostHog source upload: Maven runs offline");
            return;
        }
        if (!requireUpload) {
            String reason = reasonToSkipOptionalUpload();
            if (reason != null) {
                getLog().info(
                                "Skipping the PostHog source upload: "
                                        + reason
                                        + ". Set posthog.requireUpload to upload anyway.");
                return;
            }
        }

        List<File> roots = existingSourceRoots();
        if (roots.isEmpty()) {
            getLog().info("Skipping the PostHog source upload: none of the source roots exist");
            return;
        }
        if (proguardMapping != null && !proguardMapping.isFile()) {
            skipOrFail(
                    "The ProGuard mapping "
                            + proguardMapping
                            + " does not exist. Make ProGuard write it with -printmapping, and run"
                            + " this goal after ProGuard.");
            return;
        }
        if (proguardMapping != null) {
            long newestClass;
            try {
                newestClass = newestClassFile(classesDirectory());
            } catch (IOException e) {
                skipOrFail("Could not read the compiled classes in " + classesDirectory() + ".", e);
                return;
            }
            if (proguardMapping.lastModified() < newestClass) {
                // ProGuard writes a new mapping after the compiler, so this one is from an earlier
                // build. Its id would point this build's exceptions at the wrong names.
                skipOrFail(
                        "The ProGuard mapping "
                                + proguardMapping
                                + " is older than the compiled classes, so ProGuard hasn't run in"
                                + " this build yet. Declare posthog-maven-plugin after the plugin"
                                + " that runs ProGuard, in the same phase.");
                return;
            }
        }
        if (proguardMapping != null && !proguardJar.isFile()) {
            skipOrFail(
                    "The jar "
                            + proguardJar
                            + " does not exist. Set posthog.proguardJar to the jar ProGuard writes.");
            return;
        }

        boolean isWindows = Hog.isWindows();
        String installHint = isWindows ? WINDOWS_INSTALL_HINT : UNIX_INSTALL_HINT;
        String configured = configuredExecutable();
        if (configured != null && isPath(configured) && !isInstalledAt(configured, isWindows)) {
            skipOrFail("hog was not found at " + configured + "." + installHint);
            return;
        }
        String executable =
                Hog.resolve(
                        configured, environment, home(), project.getBasedir(), isWindows, null, null);
        if (executable == null) {
            skipOrFail("hog was not found." + installHint);
            return;
        }

        // The version check runs hog too, so cmd must pass its values on unchanged as well.
        String cmdProblem =
                cmdProblem(executable, Collections.singletonList("--version"), isWindows);
        if (cmdProblem != null) {
            skipOrFail(cmdProblem);
            return;
        }
        String versionProblem;
        try {
            versionProblem = versionProblem(executable, isWindows, installHint);
        } catch (IOException e) {
            skipOrFail("Could not run hog (" + executable + ")." + installHint, e);
            return;
        }
        if (versionProblem != null) {
            skipOrFail(versionProblem);
            return;
        }

        int exitCode;
        try {
            try {
                roots = utf8Roots(roots);
            } catch (IOException e) {
                skipOrFail("Could not copy the sources as UTF-8.", e);
                return;
            }
            List<String> args = hogArguments(roots);
            cmdProblem = cmdProblem(executable, args, isWindows);
            if (cmdProblem != null) {
                skipOrFail(cmdProblem);
                return;
            }
            String quoted = isWindows ? Hog.firstWithQuote(args) : null;
            if (quoted != null) {
                skipOrFail(
                        "Windows would not pass this value to hog unchanged, because it holds a"
                                + " double quote: "
                                + quoted);
                return;
            }

            Process process;
            try {
                process = start(executable, args, isWindows);
            } catch (IOException e) {
                skipOrFail("Could not run hog (" + executable + ")." + installHint, e);
                return;
            }
            try {
                exitCode = waitFor(process, line -> getLog().info("[hog] " + line));
            } catch (IOException e) {
                skipOrFail("Could not read the hog output.", e);
                return;
            }
        } finally {
            if (madeUtf8Copies) {
                deleteUtf8Copies();
            }
        }
        if (exitCode == Hog.EXIT_NEEDS_PERSON) {
            skipOrFail(
                    "hog exited with code "
                            + exitCode
                            + ": it found no PostHog credentials, or needs a person to log in"
                            + " again. Set HOG_PERSONAL_API_KEY and HOG_PROJECT_ID, set"
                            + " posthog.dotenvFile, log the CI job in with `hog ci setup`, or run"
                            + " `hog auth login`.");
            return;
        }
        if (exitCode == Hog.EXIT_USAGE) {
            // The version check already passed, so hog has the command. A value hog reads from
            // the environment, such as HOG_RELEASE_MODE, can still be invalid.
            skipOrFail(
                    "hog exited with code "
                            + exitCode
                            + ", because it did not accept the command or a setting. Its output"
                            + " above says which.");
            return;
        }
        if (exitCode != 0) {
            skipOrFail("hog exited with code " + exitCode + ".");
            return;
        }

        if (!metaPropertiesFile().isFile()) {
            skipOrFail("hog exited successfully but did not write " + metaPropertiesFile() + ".");
            return;
        }
        if (proguardMapping != null) {
            try {
                addMetaPropertiesToJar();
            } catch (IOException | RuntimeException e) {
                skipOrFail("Could not write " + META_PROPERTIES_FILE + " into " + proguardJar + ".", e);
                return;
            }
            getLog().info("Wrote " + META_PROPERTIES_FILE + " into " + proguardJar);
        }
    }

    /** Why an upload that is not required should not run in this build, or null when it should. */
    private String reasonToSkipOptionalUpload() {
        if (!CiEnvironment.isCi(environment)) {
            return "this is not a CI build";
        }
        // The SDK reads the first posthog-meta.properties on the classpath, so a library's file
        // can replace the application's. A module that only depends on this one, such as one that
        // runs integration tests or assembles a distribution, writes no file of its own, so this
        // module stays the application.
        for (MavenProject dependent : dependentModules()) {
            if (uploadsOwnSources(dependent)) {
                return dependent.getArtifactId()
                        + " depends on this module and uploads its own sources, so this module is a"
                        + " library. Upload its sources from "
                        + dependent.getArtifactId()
                        + " with additionalSourceRoots";
            }
        }
        return null;
    }

    /**
     * Whether {@code module} runs this goal on sources of its own. A module with pom packaging or
     * with no source directory skips the upload, so it writes no file, and so does a module that
     * turns the goal off.
     */
    private static boolean uploadsOwnSources(MavenProject module) {
        if ("pom".equals(module.getPackaging())) {
            return false;
        }
        Plugin plugin = module.getPlugin(PLUGIN_KEY);
        if (plugin == null) {
            return false;
        }
        boolean runsGoal = false;
        for (PluginExecution execution : plugin.getExecutions()) {
            runsGoal |=
                    execution.getGoals().contains(GOAL) && !isTurnedOff(module, plugin, execution);
        }
        if (!runsGoal) {
            return false;
        }
        List<File> roots = kotlinSourceDirs(module);
        for (String root : module.getCompileSourceRoots()) {
            roots.add(new File(root));
        }
        for (File root : roots) {
            if (root.isDirectory()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code execution} uploads nothing: it is bound to the phase none, or skip is true in
     * its configuration, else in the configuration of the plugin, else in the posthog.skip property
     * of the module.
     */
    private static boolean isTurnedOff(
            MavenProject module, Plugin plugin, PluginExecution execution) {
        if ("none".equalsIgnoreCase(execution.getPhase())) {
            return true;
        }
        String skip = childValue(execution.getConfiguration(), "skip");
        if (skip == null) {
            skip = childValue(plugin.getConfiguration(), "skip");
        }
        if (skip == null) {
            skip = module.getProperties().getProperty("posthog.skip");
        }
        return skip != null && Boolean.parseBoolean(skip.trim());
    }

    /**
     * Why cmd would not pass {@code executable} and {@code args} on unchanged, or null when it
     * would, or when hog runs without cmd.
     */
    private static String cmdProblem(String executable, List<String> args, boolean isWindows) {
        if (!Hog.runsThroughCmd(executable, isWindows)) {
            return null;
        }
        String problem = null;
        String unsafe = Hog.firstUnsafeForCmd(executable, args);
        if (unsafe != null) {
            problem = "would not pass this value unchanged: " + unsafe;
        } else if (Hog.cmdSplitsPath(executable, args)) {
            problem = "cannot start a path with spaces with an argument with spaces";
        } else if (Hog.cmdUnquotesPath(executable)) {
            problem =
                    "removes the quotes from a path with a space and one of "
                            + Hog.CMD_UNQUOTES_PATH_WITH;
        }
        return problem == null
                ? null
                : "hog ("
                        + executable
                        + ") runs through cmd, which "
                        + problem
                        + ". Set posthog.hogExecutable to hog.exe, which runs directly.";
    }

    boolean isOffline() {
        return session != null && session.isOffline();
    }

    /** The modules of this build that depend on this one, directly or through other modules. */
    List<MavenProject> dependentModules() {
        ProjectDependencyGraph graph = session == null ? null : session.getProjectDependencyGraph();
        return graph == null
                ? Collections.<MavenProject>emptyList()
                : graph.getDownstreamProjects(project, true);
    }

    /**
     * {@code hogExecutable} with a relative path resolved against the project directory, so that
     * a reactor build started from the parent finds it. A bare name stays as it is, for a PATH
     * lookup.
     */
    private String configuredExecutable() {
        if (Hog.isBlank(hogExecutable)) {
            return null;
        }
        String trimmed = hogExecutable.trim();
        if (!isPath(trimmed)) {
            return trimmed;
        }
        File file = new File(trimmed);
        if (!file.isAbsolute() && project.getBasedir() != null) {
            file = new File(project.getBasedir(), trimmed);
        }
        return file.toPath().normalize().toString();
    }

    private static boolean isPath(String executable) {
        return executable.contains("/") || executable.contains("\\");
    }

    // cmd also runs a path without its extension, as it runs a name from PATH.
    private static boolean isInstalledAt(String path, boolean isWindows) {
        if (new File(path).isFile()) {
            return true;
        }
        if (isWindows) {
            for (String extension : Arrays.asList(".exe", ".cmd", ".bat")) {
                if (new File(path + extension).isFile()) {
                    return true;
                }
            }
        }
        return false;
    }

    List<String> hogArguments(List<File> roots) {
        List<String> args = new ArrayList<>();
        args.add("error-tracking");
        args.add("process");
        for (File root : roots) {
            args.add(root.getAbsolutePath());
        }
        args.add("--kind");
        args.add("jvm");
        if (proguardMapping != null) {
            args.add("--mapping");
            args.add(proguardMapping.getAbsolutePath());
        }
        // process-resources has already copied the resources, so the file goes straight into the
        // classes directory that the jar, war and Spring Boot archive are built from. After
        // ProGuard, it goes into a directory of its own, and from there into the jar.
        args.add("--meta-out");
        args.add(metaDirectory().getAbsolutePath());
        // One token each, so hog never reads a value such as --host=... as an option of its own.
        if (!Hog.isBlank(releaseName)) {
            args.add("--release-name=" + releaseName);
        }
        if (!Hog.isBlank(releaseVersion)) {
            args.add("--release-version=" + releaseVersion);
        }
        // hog prints JSON when its output is a pipe. Text keeps the build log readable.
        args.add("-o");
        args.add("text");
        return args;
    }

    private List<File> existingSourceRoots() throws MojoExecutionException {
        Set<File> defaults = new LinkedHashSet<>();
        Set<File> configured = new LinkedHashSet<>();
        if (sourceRoots != null && !sourceRoots.isEmpty()) {
            for (File root : sourceRoots) {
                configured.add(normalized(root));
            }
        } else {
            for (String root : project.getCompileSourceRoots()) {
                defaults.add(normalized(new File(root)));
            }
            for (File root : kotlinSourceDirs(project)) {
                defaults.add(normalized(root));
            }
        }
        if (additionalSourceRoots != null) {
            for (File root : additionalSourceRoots) {
                configured.add(normalized(root));
            }
        }

        Set<File> existing = new LinkedHashSet<>();
        for (File root : defaults) {
            if (root.isDirectory()) {
                existing.add(root);
            } else {
                getLog().debug("Skipping missing source root " + root);
            }
        }
        for (File root : configured) {
            if (root.isDirectory()) {
                existing.add(root);
                continue;
            }
            // A configured directory that does not exist is usually a typo, which would leave
            // its sources out of the upload unnoticed.
            if (requireUpload) {
                throw new MojoExecutionException("The source root " + root + " does not exist");
            }
            getLog().warn("Skipping the source root " + root + ": it does not exist");
        }
        return new ArrayList<>(existing);
    }

    // Normalized, so that ${project.basedir}/. and the project directory count as one root.
    private static File normalized(File file) {
        return file.getAbsoluteFile().toPath().normalize().toFile();
    }

    /**
     * The directories that kotlin-maven-plugin compiles from its {@code <sourceDirs>}. A project
     * with Java and Kotlin sources usually lists {@code src/main/kotlin} there, as the Kotlin docs
     * show, and that list never becomes a compile source root of the project.
     */
    private static List<File> kotlinSourceDirs(MavenProject module) {
        List<File> dirs = new ArrayList<>();
        Plugin kotlin = module.getPlugin(KOTLIN_MAVEN_PLUGIN);
        if (kotlin == null) {
            return dirs;
        }
        addSourceDirs(kotlin.getConfiguration(), module.getBasedir(), dirs);
        for (PluginExecution execution : kotlin.getExecutions()) {
            if (execution.getGoals().contains("compile")) {
                addSourceDirs(execution.getConfiguration(), module.getBasedir(), dirs);
            }
        }
        return dirs;
    }

    /**
     * Copies of the roots with UTF-8 text when the compiler reads the sources in another encoding,
     * otherwise the roots themselves.
     */
    private List<File> utf8Roots(List<File> roots) throws IOException {
        Charset encoding = sourceEncoding(Charset.defaultCharset());
        if (Utf8Sources.isUtf8(encoding)) {
            return roots;
        }
        File buildDirectory = new File(project.getBuild().getDirectory());
        // Set before the copy, so that copies a failed copy left behind are deleted too.
        madeUtf8Copies = true;
        return Utf8Sources.copy(roots, encoding, utf8CopiesDirectory(buildDirectory), buildDirectory);
    }

    private static File utf8CopiesDirectory(File buildDirectory) {
        return new File(buildDirectory, "posthog/utf8-sources");
    }

    // The copies hold the project's sources. A CI job that archives the target directory would
    // otherwise publish them next to the binaries.
    private void deleteUtf8Copies() {
        File buildDirectory = new File(project.getBuild().getDirectory());
        try {
            Utf8Sources.delete(utf8CopiesDirectory(buildDirectory), buildDirectory);
        } catch (IOException e) {
            getLog().warn("Could not delete the UTF-8 copies of the sources: " + e.getMessage());
        }
    }

    /**
     * The encoding maven-compiler-plugin reads the sources in: its {@code encoding} parameter,
     * else {@code project.build.sourceEncoding}, else the platform default. The default is UTF-8
     * from Java 18 on, and often windows-1252 on Windows before that.
     */
    Charset sourceEncoding(Charset platformDefault) {
        String encoding = null;
        Plugin compiler = project.getPlugin(COMPILER_PLUGIN);
        if (compiler != null) {
            for (PluginExecution execution : compiler.getExecutions()) {
                if (execution.getGoals().contains("compile")) {
                    encoding = childValue(execution.getConfiguration(), "encoding");
                    if (encoding != null) {
                        break;
                    }
                }
            }
            if (encoding == null) {
                encoding = childValue(compiler.getConfiguration(), "encoding");
            }
        }
        if (encoding == null) {
            encoding = project.getProperties().getProperty("project.build.sourceEncoding");
        }
        if (Hog.isBlank(encoding)) {
            return platformDefault;
        }
        try {
            return Charset.forName(encoding.trim());
        } catch (IllegalArgumentException e) {
            getLog().warn("Unknown source encoding " + encoding + ", uploading the sources as is");
            return StandardCharsets.UTF_8;
        }
    }

    private static String childValue(Object configuration, String name) {
        if (!(configuration instanceof Xpp3Dom)) {
            return null;
        }
        Xpp3Dom child = ((Xpp3Dom) configuration).getChild(name);
        return child != null && !Hog.isBlank(child.getValue()) ? child.getValue().trim() : null;
    }

    private static void addSourceDirs(Object configuration, File basedir, List<File> dirs) {
        if (!(configuration instanceof Xpp3Dom)) {
            return;
        }
        Xpp3Dom sourceDirs = ((Xpp3Dom) configuration).getChild("sourceDirs");
        if (sourceDirs == null) {
            return;
        }
        for (Xpp3Dom sourceDir : sourceDirs.getChildren()) {
            if (Hog.isBlank(sourceDir.getValue())) {
                continue;
            }
            File dir = new File(sourceDir.getValue().trim());
            dirs.add(dir.isAbsolute() ? dir : new File(basedir, dir.getPath()));
        }
    }

    private void deleteStaleMetaProperties() throws MojoExecutionException {
        // A build that sets proguardMapping writes the file elsewhere, but one before it may have
        // written it into the classes directory.
        File inClasses = new File(classesDirectory(), META_PROPERTIES_FILE);
        if (inClasses.exists() && !inClasses.delete()) {
            throw new MojoExecutionException("Could not delete the stale " + inClasses);
        }
        if (proguardMapping == null) {
            return;
        }
        // The directory holds only the file hog writes, so the whole directory goes, as in the
        // Gradle plugin.
        Path build = new File(project.getBuild().getDirectory()).toPath().toAbsolutePath().normalize();
        Path meta = metaDirectory().toPath().toAbsolutePath().normalize();
        try {
            BuildFiles.refuseLinksBelow(build, meta);
            BuildFiles.delete(meta);
            Files.createDirectories(meta);
        } catch (IOException e) {
            throw new MojoExecutionException("Could not clear " + meta + ": " + e.getMessage(), e);
        }
    }

    private File metaPropertiesFile() {
        return new File(metaDirectory(), META_PROPERTIES_FILE);
    }

    private File metaDirectory() {
        return proguardMapping == null
                ? classesDirectory()
                : new File(project.getBuild().getDirectory(), "posthog/meta");
    }

    /**
     * Deletes the file from the jar, where ProGuard copies it from the classes directory of a build
     * before this one set {@code proguardMapping}.
     */
    private void deleteMetaPropertiesFromJar() throws MojoExecutionException {
        if (!proguardJar.isFile()) {
            return;
        }
        try (FileSystem jar = openJar()) {
            Files.deleteIfExists(jar.getPath(META_PROPERTIES_FILE));
        } catch (IOException | RuntimeException e) {
            throw new MojoExecutionException(
                    "Could not delete the stale " + META_PROPERTIES_FILE + " from " + proguardJar, e);
        }
    }

    private void addMetaPropertiesToJar() throws IOException {
        try (FileSystem jar = openJar()) {
            Path entry = jar.getPath(META_PROPERTIES_FILE);
            Files.copy(metaPropertiesFile().toPath(), entry, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * When the newest .class file under {@code directory} was written, or 0 when it has none. The
     * walk enters no link or Windows junction below {@code directory}, because the compiler writes
     * none, and a tree with several links back to itself would have the walk visit the same
     * folders under more and more paths.
     */
    static long newestClassFile(File directory) throws IOException {
        if (!directory.isDirectory()) {
            return 0;
        }
        Path root = directory.toPath().toRealPath();
        long[] newest = {0};
        Files.walkFileTree(
                root,
                new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult preVisitDirectory(
                            Path dir, BasicFileAttributes attributes) {
                        return attributes.isOther()
                                ? FileVisitResult.SKIP_SUBTREE
                                : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                        if (attributes.isRegularFile()
                                && file.getFileName().toString().endsWith(".class")) {
                            newest[0] =
                                    Math.max(newest[0], attributes.lastModifiedTime().toMillis());
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
        return newest[0];
    }

    // The zip file system writes the jar again when it closes, and only when an entry changed. A
    // jar: URI would end the archive path at the first "!/", so a path such as lib.jar!/app.jar
    // would open lib.jar. The Path overload opens the file itself.
    private FileSystem openJar() throws IOException {
        return FileSystems.newFileSystem(proguardJar.toPath(), (ClassLoader) null);
    }

    private File classesDirectory() {
        return new File(project.getBuild().getOutputDirectory());
    }

    private static File home() {
        return new File(System.getProperty("user.home"));
    }

    private void skipOrFail(String message) throws MojoExecutionException {
        skipOrFail(message, null);
    }

    private void skipOrFail(String message, Exception cause) throws MojoExecutionException {
        if (requireUpload) {
            throw new MojoExecutionException(message, cause);
        }
        getLog().warn(
                message
                        + " Skipping the PostHog source upload, so exceptions from this build show"
                        + " no source code. Set posthog.requireUpload to fail the build instead.");
    }

    private Process start(String executable, List<String> args, boolean isWindows)
            throws IOException {
        List<String> command =
                Hog.commandLine(
                        executable, args, isWindows, Hog.systemRoot(this.environment, isWindows));
        getLog().debug("Running " + String.join(" ", command));

        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        if (project.getBasedir() != null) {
            // hog reads the release's git details and posthog.json from this directory.
            builder.directory(project.getBasedir());
        }
        Map<String, String> childEnvironment = builder.environment();
        childEnvironment.putAll(Hog.cmdVariables(executable, isWindows));
        if (dotenvFile != null) {
            childEnvironment.put(Hog.DOTENV_FILE_VARIABLE, dotenvFile.getAbsolutePath());
        }
        String path = Hog.launcherPath(executable, childEnvironment, home(), isWindows, null);
        if (path != null) {
            childEnvironment.put(Hog.pathKey(childEnvironment, isWindows), path);
        }
        Process process = builder.start();
        // hog reads no input. A closed stdin ends a launcher that waits for input.
        process.getOutputStream().close();
        return process;
    }

    /**
     * Why this executable can't upload JVM sources, or null when it is a new enough hog. It runs
     * {@code --version}, which needs no credentials and sends nothing to PostHog.
     */
    private String versionProblem(String executable, boolean isWindows, String installHint)
            throws IOException, MojoExecutionException {
        List<String> output = new ArrayList<>();
        Integer exitCode =
                waitForVersion(
                        start(executable, Collections.singletonList("--version"), isWindows), output);
        if (exitCode == null) {
            return "Could not run hog ("
                    + executable
                    + "): `hog --version` did not finish in "
                    + hogVersionTimeoutMillis / 1000
                    + " seconds.";
        }
        String firstLine = output.isEmpty() ? "" : output.get(0).trim();
        getLog().debug(executable + " --version exited with " + exitCode + ": " + firstLine);
        // The output holds stderr too, where a launcher can warn before hog prints its version,
        // as Node does when NODE_OPTIONS holds a deprecated flag.
        String versionLine = firstLine;
        for (String line : output) {
            if (line.trim().startsWith("posthog-cli") || Hog.isVersion(line)) {
                versionLine = line.trim();
                break;
            }
        }

        if (versionLine.startsWith("posthog-cli")) {
            return "posthog-cli can't upload JVM sources." + installHint;
        }
        if (exitCode != 0) {
            return "Could not run hog ("
                    + executable
                    + "): --version exited with code "
                    + exitCode
                    + (firstLine.isEmpty() ? "" : ": " + firstLine)
                    + "."
                    + installHint;
        }
        return Hog.versionProblem(versionLine, proguardMapping != null);
    }

    /**
     * Waits for the {@code hog --version} process and adds the lines it printed to {@code output}.
     * Returns its exit code, or null when it ran longer than {@link #hogVersionTimeoutMillis} and
     * was destroyed, so a hung launcher can't hold the build until the CI job's time limit.
     */
    private Integer waitForVersion(Process process, List<String> output)
            throws MojoExecutionException {
        // A blocking read on this thread would wait for as long as the launcher prints nothing.
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        Thread reader =
                new Thread(
                        () -> {
                            try (BufferedReader in =
                                    new BufferedReader(
                                            new InputStreamReader(
                                                    process.getInputStream(),
                                                    StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = in.readLine()) != null) {
                                    lines.add(line);
                                }
                            } catch (IOException e) {
                                // The process was destroyed. The lines read so far stay in the
                                // output.
                            }
                        },
                        "posthog-hog-version");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(hogVersionTimeoutMillis, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return null;
            }
            reader.join(HOG_VERSION_OUTPUT_WAIT_MILLIS);
        } catch (InterruptedException e) {
            process.destroy();
            Thread.currentThread().interrupt();
            throw new MojoExecutionException("Interrupted while waiting for hog", e);
        }
        synchronized (lines) {
            output.addAll(lines);
        }
        return process.exitValue();
    }

    private int waitFor(Process process, Consumer<String> onLine)
            throws IOException, MojoExecutionException {
        try (BufferedReader reader =
                new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                onLine.accept(line);
            }
            return process.waitFor();
        } catch (IOException e) {
            process.destroy();
            throw e;
        } catch (InterruptedException e) {
            process.destroy();
            Thread.currentThread().interrupt();
            throw new MojoExecutionException("Interrupted while waiting for hog", e);
        }
    }
}
