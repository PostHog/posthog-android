package com.posthog.maven;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.ProjectDependencyGraph;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.AbstractMojo;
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
 * <p>Runs {@code posthog-cli jvm upload} after compilation, so the upload includes the sources that
 * annotation processors generate. The file goes into the classes directory, never into {@code
 * src}, so every build carries the id of the sources it compiled.
 *
 * <p>Unless {@code requireUpload} is set, only a CI build of an application module uploads, and a
 * problem with the upload never fails the build.
 */
@Mojo(name = "upload-sources", defaultPhase = LifecyclePhase.PROCESS_CLASSES, threadSafe = true)
public class UploadSourcesMojo extends AbstractMojo {
    static final String META_PROPERTIES_FILE = "posthog-meta.properties";

    private static final String KOTLIN_MAVEN_PLUGIN = "org.jetbrains.kotlin:kotlin-maven-plugin";
    private static final String COMPILER_PLUGIN = "org.apache.maven.plugins:maven-compiler-plugin";

    private static final String INSTALL_HINT =
            ". Install it (npm install -g @posthog/cli) or set posthog.cliExecutable.";
    private static final String UPDATE_HINT =
            ". Update it (npm install -g @posthog/cli@latest or brew upgrade posthog-cli) or set"
                    + " posthog.cliExecutable.";

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true)
    MavenSession session;

    /** The environment the build runs in. Tests replace it. */
    Map<String, String> environment = System.getenv();

    /** Skips the upload. The build then ships no id, so its exceptions show no source code. */
    @Parameter(property = "posthog.skip", defaultValue = "false")
    boolean skip;

    /**
     * Makes the upload required. By default only a CI build of an application module uploads, so
     * local builds do not upload work in progress or need the network. When posthog-cli or PostHog
     * credentials are missing, or the upload fails, the plugin warns and the build goes on without
     * an id. With this set, every build uploads, also outside CI, and each of those problems fails
     * the build. Set it in the build that deploys the application, for example in a Dockerfile,
     * so that it never ships a build whose exceptions show no source code.
     */
    @Parameter(property = "posthog.requireUpload", defaultValue = "false")
    boolean requireUpload;

    /**
     * Path to posthog-cli. When unset, the plugin looks in {@code ~/.posthog/posthog-cli}, then on
     * PATH, then in common install locations.
     */
    @Parameter(property = "posthog.cliExecutable")
    String cliExecutable;

    /**
     * A dotenv file posthog-cli reads its credentials from ({@code POSTHOG_CLI_HOST}, {@code
     * POSTHOG_CLI_PROJECT_ID}, {@code POSTHOG_CLI_API_KEY}). Without one, posthog-cli reads the
     * environment and the credentials saved by {@code posthog-cli login}.
     */
    @Parameter(property = "posthog.dotenvFile")
    File dotenvFile;

    /** The release the build belongs to. Exceptions from the build report it. */
    @Parameter(property = "posthog.releaseName", defaultValue = "${project.artifactId}")
    String releaseName;

    /**
     * The version of that release. When unset, posthog-cli uses the current git commit, from the
     * repository or from the CI environment, so every deployed commit is its own release. A
     * project version such as {@code 0.0.1-SNAPSHOT} often stays the same across deploys. A build
     * with no git commit and no version has no release, so its exceptions report none.
     */
    @Parameter(property = "posthog.releaseVersion")
    String releaseVersion;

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

    @Override
    public void execute() throws MojoExecutionException {
        // A file left by an earlier build would point this build's exceptions at that build's
        // sources, so it goes first, and a skipped or failed run leaves no id behind.
        deleteStaleMetaProperties();

        if (skip) {
            getLog().info("Skipping the PostHog source upload (posthog.skip is true)");
            return;
        }

        if ("pom".equals(project.getPackaging())) {
            getLog().info("Skipping the PostHog source upload: the project has pom packaging");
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

        boolean isWindows = PostHogCli.isWindows();
        String configured = configuredExecutable();
        if (configured != null && isPath(configured) && !isInstalledAt(configured, isWindows)) {
            skipOrFail("posthog-cli was not found at " + configured + INSTALL_HINT, null);
            return;
        }
        String executable =
                PostHogCli.resolve(
                        configured,
                        System.getenv(),
                        new File(System.getProperty("user.home")),
                        isWindows);
        if (executable == null) {
            skipOrFail("posthog-cli was not found" + INSTALL_HINT, null);
            return;
        }

        roots = utf8Roots(roots);
        List<String> args = cliArguments(roots);
        if (PostHogCli.runsThroughCmd(executable, isWindows)) {
            List<String> values = new ArrayList<>(args);
            values.add(0, executable);
            String unsafe = PostHogCli.firstUnsafeForCmd(values);
            if (unsafe == null && PostHogCli.cmdSplitsPath(executable, args)) {
                skipOrFail(
                        "posthog-cli ("
                                + executable
                                + ") runs through cmd, which cannot start a path with spaces"
                                + " together with an argument with spaces. Set"
                                + " posthog.cliExecutable to posthog-cli.exe, which runs directly.",
                        null);
                return;
            }
            if (unsafe != null) {
                skipOrFail(
                        "posthog-cli ("
                                + executable
                                + ") runs through cmd, which would not pass this value unchanged: "
                                + unsafe
                                + ". Set posthog.cliExecutable to posthog-cli.exe, which runs"
                                + " directly.",
                        null);
                return;
            }
        }

        Process process;
        try {
            // A posthog-cli from before `jvm upload` exits with an error on the unknown
            // subcommand, which would fail the build even when the upload is optional.
            String problem = jvmUploadProblem(executable, isWindows);
            if (problem != null) {
                skipOrFail(problem, null);
                return;
            }
            process = start(executable, args, isWindows);
        } catch (IOException e) {
            skipOrFail("Could not run posthog-cli (" + executable + ")" + INSTALL_HINT, e);
            return;
        }
        int exitCode;
        try {
            exitCode = waitFor(process);
        } catch (IOException e) {
            deleteStaleMetaProperties();
            skipOrFail("Could not read the posthog-cli output.", e);
            return;
        }
        if (exitCode != 0) {
            // posthog-cli writes the file only after a successful upload, but an id from a failed
            // run must never ship.
            deleteStaleMetaProperties();
            skipOrFail("posthog-cli exited with code " + exitCode + ".", null);
            return;
        }

        File written = new File(classesDirectory(), META_PROPERTIES_FILE);
        if (!written.isFile()) {
            if (requireUpload) {
                throw new MojoExecutionException(
                        "posthog-cli exited successfully but did not write " + written);
            }
            // posthog-cli skips the upload when it finds no credentials, and logs why.
            getLog().warn(
                    "The PostHog source upload was skipped, so exceptions from this build show no"
                            + " source code. Set posthog.requireUpload to fail the build instead.");
        }
    }

    /** Why an upload that is not required should not run in this build, or null when it should. */
    private String reasonToSkipOptionalUpload() {
        if (!CiEnvironment.isCi(environment)) {
            return "this is not a CI build";
        }
        if (isOffline()) {
            return "Maven runs offline";
        }
        // The SDK reads the first posthog-meta.properties on the classpath, so a library's file
        // can replace the application's.
        List<MavenProject> dependents = dependentModules();
        if (!dependents.isEmpty()) {
            return dependents.get(0).getArtifactId()
                    + " depends on this module, so it is a library. Upload its sources from the"
                    + " application module with additionalSourceRoots";
        }
        return null;
    }

    boolean isOffline() {
        return session != null && session.isOffline();
    }

    /** The modules of this build that depend on this one. */
    List<MavenProject> dependentModules() {
        ProjectDependencyGraph graph = session == null ? null : session.getProjectDependencyGraph();
        return graph == null
                ? Collections.<MavenProject>emptyList()
                : graph.getDownstreamProjects(project, false);
    }

    /**
     * {@code cliExecutable} with a relative path resolved against the project directory, so that
     * a reactor build started from the parent finds it. A bare name stays as it is, for a PATH
     * lookup.
     */
    private String configuredExecutable() {
        if (!isNotBlank(cliExecutable)) {
            return null;
        }
        String trimmed = cliExecutable.trim();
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

    List<String> cliArguments(List<File> roots) {
        List<String> args = new ArrayList<>();
        // A global option, so it goes before the subcommand.
        if (dotenvFile != null) {
            args.add("--dotenv-file");
            args.add(dotenvFile.getAbsolutePath());
        }
        args.add("jvm");
        args.add("upload");
        for (File root : roots) {
            args.add("--source");
            args.add(root.getAbsolutePath());
        }
        // process-resources has already copied the resources, so the file goes straight into the
        // classes directory that the jar, war and Spring Boot archive are built from.
        args.add("--meta-out");
        args.add(classesDirectory().getAbsolutePath());
        if (!requireUpload) {
            args.add("--skip-without-credentials");
        }
        if (isNotBlank(releaseName)) {
            args.add("--release-name");
            args.add(releaseName);
        }
        if (isNotBlank(releaseVersion)) {
            args.add("--release-version");
            args.add(releaseVersion);
        }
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
            for (File root : kotlinSourceDirs()) {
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
    private List<File> kotlinSourceDirs() {
        List<File> dirs = new ArrayList<>();
        Plugin kotlin = project.getPlugin(KOTLIN_MAVEN_PLUGIN);
        if (kotlin == null) {
            return dirs;
        }
        addSourceDirs(kotlin.getConfiguration(), dirs);
        for (PluginExecution execution : kotlin.getExecutions()) {
            if (execution.getGoals().contains("compile")) {
                addSourceDirs(execution.getConfiguration(), dirs);
            }
        }
        return dirs;
    }

    /**
     * Copies of the roots with UTF-8 text when the compiler reads the sources in another encoding,
     * otherwise the roots themselves.
     */
    private List<File> utf8Roots(List<File> roots) throws MojoExecutionException {
        Charset encoding = sourceEncoding(Charset.defaultCharset());
        if (Utf8Sources.isUtf8(encoding)) {
            return roots;
        }
        File buildDirectory = new File(project.getBuild().getDirectory());
        try {
            return Utf8Sources.copy(
                    roots, encoding, new File(buildDirectory, "posthog/utf8-sources"), buildDirectory);
        } catch (IOException e) {
            throw new MojoExecutionException("Could not copy the sources as UTF-8", e);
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
                if (encoding == null && execution.getGoals().contains("compile")) {
                    encoding = childValue(execution.getConfiguration(), "encoding");
                }
            }
            if (encoding == null) {
                encoding = childValue(compiler.getConfiguration(), "encoding");
            }
        }
        if (encoding == null) {
            encoding = project.getProperties().getProperty("project.build.sourceEncoding");
        }
        if (!isNotBlank(encoding)) {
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
        return child != null && isNotBlank(child.getValue()) ? child.getValue().trim() : null;
    }

    private void addSourceDirs(Object configuration, List<File> dirs) {
        if (!(configuration instanceof Xpp3Dom)) {
            return;
        }
        Xpp3Dom sourceDirs = ((Xpp3Dom) configuration).getChild("sourceDirs");
        if (sourceDirs == null) {
            return;
        }
        for (Xpp3Dom sourceDir : sourceDirs.getChildren()) {
            String value = sourceDir.getValue();
            if (value == null || value.trim().isEmpty()) {
                continue;
            }
            File dir = new File(value.trim());
            dirs.add(dir.isAbsolute() ? dir : new File(project.getBasedir(), value.trim()));
        }
    }

    private void deleteStaleMetaProperties() throws MojoExecutionException {
        File stale = new File(classesDirectory(), META_PROPERTIES_FILE);
        if (stale.exists() && !stale.delete()) {
            throw new MojoExecutionException("Could not delete the stale " + stale);
        }
    }

    private File classesDirectory() {
        return new File(project.getBuild().getOutputDirectory());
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

    /**
     * Why this posthog-cli cannot run {@code jvm upload} with every option the plugin passes, or
     * null when it can. It asks for the command's help, which needs no credentials and sends
     * nothing to PostHog.
     */
    private String jvmUploadProblem(String executable, boolean isWindows)
            throws IOException, MojoExecutionException {
        Process process = start(executable, Arrays.asList("jvm", "upload", "--help"), isWindows);
        StringBuilder help = new StringBuilder();
        try (BufferedReader reader =
                new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                help.append(line).append('\n');
            }
            int exitCode = process.waitFor();
            String output = help.toString();
            getLog().debug("posthog-cli jvm upload --help exited with " + exitCode + ":\n" + output);
            if (exitCode == 0 && output.contains("--skip-without-credentials")) {
                return null;
            }
            // How clap rejects a subcommand or an option it does not know.
            if (exitCode == 0
                    || output.contains("unrecognized subcommand")
                    || output.contains("unexpected argument")) {
                return "posthog-cli (" + executable + ") is too old: it has no jvm upload command"
                        + UPDATE_HINT;
            }
            String firstLine = output.trim().split("\n", 2)[0];
            return "Could not run posthog-cli ("
                    + executable
                    + "): it exited with code "
                    + exitCode
                    + (firstLine.isEmpty() ? "" : ": " + firstLine)
                    + INSTALL_HINT;
        } catch (InterruptedException e) {
            process.destroy();
            Thread.currentThread().interrupt();
            throw new MojoExecutionException("Interrupted while waiting for posthog-cli", e);
        }
    }

    private Process start(String executable, List<String> args, boolean isWindows)
            throws IOException {
        List<String> command = PostHogCli.commandLine(executable, args, isWindows);
        getLog().debug("Running " + String.join(" ", command));

        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        if (project.getBasedir() != null) {
            // posthog-cli reads the release's git details from the repository of the first source
            // root, which a standard build keeps inside the same repository as this directory.
            builder.directory(project.getBasedir());
        }
        Map<String, String> environment = builder.environment();
        String path =
                PostHogCli.launcherPath(
                        executable,
                        environment,
                        new File(System.getProperty("user.home")),
                        isWindows,
                        null);
        if (path != null) {
            environment.put(PostHogCli.pathKey(environment, isWindows), path);
        }
        return builder.start();
    }

    private int waitFor(Process process) throws IOException, MojoExecutionException {
        try (BufferedReader reader =
                new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                getLog().info("[posthog-cli] " + line);
            }
            return process.waitFor();
        } catch (IOException e) {
            process.destroy();
            throw e;
        } catch (InterruptedException e) {
            process.destroy();
            Thread.currentThread().interrupt();
            throw new MojoExecutionException("Interrupted while waiting for posthog-cli", e);
        }
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
