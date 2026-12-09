package com.posthog.maven;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds hog, PostHog's command line, and builds the command line that runs it. It looks for hog in
 * the same places and order as the PostHog Android Gradle plugin.
 */
final class Hog {
    static final String EXECUTABLE = "hog";

    static final String DOTENV_FILE_VARIABLE = "HOG_DOTENV_FILE";

    // The first hog release with `hog error-tracking bundle`.
    static final String MIN_HOG_VERSION = "1.1.0";

    // The first hog release whose `hog error-tracking process` takes --mapping.
    static final String MIN_HOG_VERSION_FOR_MAPPING = "1.2.0";

    private static final Pattern VERSION = Pattern.compile("^(?:hog )?v?(\\d+)\\.(\\d+)\\.(\\d+)");

    static final int EXIT_USAGE = 2;
    /** hog's exit code when a person has to act first, such as logging in. */
    static final int EXIT_NEEDS_PERSON = 3;

    private static final String CMD_UNSAFE_CHARACTERS = "&|<>^%!\"\r\n";

    /**
     * With one of these in a path with a space, {@code cmd /c} removes the quotes around the path.
     * The other characters that do this are in {@link #CMD_UNSAFE_CHARACTERS}.
     */
    static final String CMD_UNQUOTES_PATH_WITH = "()@";
    private static final String WINDOWS_DEFAULT_PATHEXT = ".COM;.EXE;.BAT;.CMD";
    private static final List<String> NPM_PLATFORM_PACKAGES =
            Arrays.asList("@posthog/hog-windows-x64", "@posthog/hog-windows-arm64");

    private Hog() {}

    /**
     * Returns the hog to run, or null when none is installed. A configured value other than a bare
     * {@code hog} is used verbatim.
     *
     * <p>Outside Windows, this checks PATH, then where the install script, npm under nvm and
     * Homebrew put hog, which a build launched from an IDE may not have on PATH, and last the npm
     * launcher in {@code node_modules/.bin} of {@code workingDirectory} or its parent, when node is
     * installed to run it. On Windows, it checks PATH as cmd does, then where the install script
     * puts {@code hog.exe}.
     *
     * <p>{@code installLocations} and {@code nodeLocations} replace the default locations when they
     * are not null.
     */
    static String resolve(
            String configured,
            Map<String, String> environment,
            File home,
            File workingDirectory,
            boolean isWindows,
            List<File> installLocations,
            List<File> nodeLocations) {
        if (!isBlank(configured)) {
            String trimmed = configured.trim();
            if (!trimmed.equals(EXECUTABLE)) {
                return trimmed;
            }
        }

        if (isWindows) {
            String onPath = findOnWindowsPath(environment);
            if (onPath != null) {
                return onPath;
            }
            List<File> locations =
                    installLocations != null ? installLocations : windowsInstallLocations(home);
            File installed = firstRunnable(locations, true);
            return installed != null ? installed.getAbsolutePath() : null;
        }

        File onPath = findOnPath(EXECUTABLE, environment, false);
        if (onPath != null) {
            return onPath.getAbsolutePath();
        }

        List<File> locations =
                installLocations != null ? installLocations : unixInstallLocations(home);
        File installed = firstRunnable(locations, false);
        if (installed != null) {
            return installed.getAbsolutePath();
        }

        List<File> projectDirectories = new ArrayList<>();
        if (workingDirectory != null) {
            projectDirectories.add(workingDirectory);
            if (workingDirectory.getParentFile() != null) {
                projectDirectories.add(workingDirectory.getParentFile());
            }
        }
        for (File directory : projectDirectories) {
            File launcher = new File(directory, "node_modules/.bin/" + EXECUTABLE);
            if (isRunnable(launcher, false)) {
                return resolveNode(environment, home, false, nodeLocations) != null
                        ? launcher.getAbsolutePath()
                        : null;
            }
        }
        return null;
    }

    /**
     * Finds hog the way cmd does, trying each PATHEXT extension in each PATH folder. A native
     * {@code hog.exe} runs directly. Any other hit, such as the npm {@code hog.cmd} shim, gives way
     * to the {@code hog.exe} of the npm platform package next to it, so the arguments never pass
     * through cmd. Without one, the shim runs through cmd.
     */
    private static String findOnWindowsPath(Map<String, String> environment) {
        String path = variable(environment, "PATH", true);
        if (path == null) {
            return null;
        }
        String pathExt = variable(environment, "PATHEXT", true);
        List<String> extensions = new ArrayList<>();
        for (String extension : (pathExt != null ? pathExt : WINDOWS_DEFAULT_PATHEXT).split(";")) {
            if (!isBlank(extension)) {
                extensions.add(extension.trim().toLowerCase(Locale.ROOT));
            }
        }

        for (String directory : pathEntries(path, true)) {
            for (String extension : extensions) {
                File launcher = new File(directory, EXECUTABLE + extension);
                if (!isRunnable(launcher, true)) {
                    continue;
                }
                if (extension.equals(".exe")) {
                    return launcher.getAbsolutePath();
                }
                File npmExe = npmInstalledExe(launcher);
                return npmExe != null ? npmExe.getAbsolutePath() : launcher.getAbsolutePath();
            }
        }
        return null;
    }

    /**
     * The {@code hog.exe} of the npm platform package that the {@code hog.cmd} shim starts, which
     * has {@code hog-worker.exe} next to it. A global install puts the shim in the npm prefix, next
     * to {@code node_modules}. A project install puts it in {@code node_modules/.bin}. The platform
     * package sits next to the {@code hog} package, or inside it.
     *
     * <p>Only those two layouts are searched, so the binary always belongs to the installation of
     * the shim. For a shim in another folder, such as {@code C:\tools\bin}, the parent folder
     * {@code C:\tools} is not part of an npm installation, and a {@code hog.exe} there is not the
     * one the shim starts.
     */
    static File npmInstalledExe(File shim) {
        File shimDirectory = shim.getAbsoluteFile().getParentFile();
        File parent = shimDirectory.getParentFile();
        List<File> nodeModules = new ArrayList<>();
        nodeModules.add(new File(shimDirectory, "node_modules"));
        if (parent != null
                && shimDirectory.getName().equalsIgnoreCase(".bin")
                && parent.getName().equalsIgnoreCase("node_modules")) {
            nodeModules.add(parent);
        }

        for (File modules : nodeModules) {
            for (String platformPackage : NPM_PLATFORM_PACKAGES) {
                String binary = platformPackage + "/bin/" + EXECUTABLE + ".exe";
                for (File candidate :
                        Arrays.asList(
                                new File(modules, binary),
                                new File(modules, EXECUTABLE + "/node_modules/" + binary))) {
                    if (candidate.isFile()) {
                        return candidate;
                    }
                }
            }
        }
        return null;
    }

    // install.ps1 puts hog.exe here and adds the folder to the user PATH, which a build started
    // before the install does not see.
    private static List<File> windowsInstallLocations(File home) {
        return Collections.singletonList(new File(home, ".local/bin/" + EXECUTABLE + ".exe"));
    }

    private static List<File> unixInstallLocations(File home) {
        List<File> locations = new ArrayList<>();
        locations.add(new File(home, ".local/bin/" + EXECUTABLE));
        locations.addAll(nvmBinaries(home, EXECUTABLE));
        locations.add(new File("/usr/local/bin/" + EXECUTABLE));
        locations.add(new File("/opt/homebrew/bin/" + EXECUTABLE));
        return locations;
    }

    /**
     * On Windows a path that is not an .exe is a launcher such as the npm {@code hog.cmd} shim,
     * which only cmd can run. An .exe runs directly, which also keeps cmd from mangling a quoted
     * path with spaces. cmd runs from {@code systemRoot}, because Windows looks for a bare cmd in
     * the working directory of Maven before System32, so a cmd.exe in the checkout would run.
     */
    static List<String> commandLine(
            String executable, List<String> args, boolean isWindows, String systemRoot) {
        List<String> command = new ArrayList<>();
        if (runsThroughCmd(executable, isWindows)) {
            String root = isBlank(systemRoot) ? "C:\\Windows" : systemRoot.trim();
            command.add(root.replaceAll("\\\\+$", "") + "\\System32\\cmd.exe");
            // /d skips the AutoRun commands in the registry. /v:off keeps delayed expansion off,
            // also where the registry turns it on.
            command.add("/d");
            command.add("/v:off");
            command.add("/c");
        }
        command.add(executable);
        command.addAll(args);
        return command;
    }

    static boolean runsThroughCmd(String executable, boolean isWindows) {
        return isWindows && !executable.toLowerCase(Locale.ROOT).endsWith(".exe");
    }

    /**
     * The variables that hog gets when it runs through cmd. cmd looks for a bare name in its
     * working directory before PATH, and the goal starts hog in the project directory. The npm
     * {@code hog.cmd} shim starts a bare {@code node} when no {@code node.exe} is next to it, so a
     * {@code node.exe} in the checkout would run with the upload credentials. With
     * NoDefaultCurrentDirectoryInExePath set, cmd looks for a bare name on PATH only.
     */
    static Map<String, String> cmdVariables(String executable, boolean isWindows) {
        return runsThroughCmd(executable, isWindows)
                ? Collections.singletonMap("NoDefaultCurrentDirectoryInExePath", "1")
                : Collections.<String, String>emptyMap();
    }

    /**
     * Whether Java quotes {@code value} when it joins the command line on Windows. OpenJDK quotes
     * a value that is empty or holds any space or whitespace character, such as a no-break space.
     * Older JDK 8 builds quote only a space or a tab, so this can say yes where such a JDK does not
     * quote. The checks that use it then refuse a command that would run, never the reverse.
     */
    static boolean javaQuotes(String value) {
        if (value.isEmpty()) {
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isSpaceChar(c) || Character.isWhitespace(c)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether cmd would cut a path with spaces short. Java quotes the path, and any argument, as
     * {@link #javaQuotes} says. When the line then holds more than two quotes, {@code cmd /c}
     * removes the first and the last one, which leaves the path unquoted.
     */
    static boolean cmdSplitsPath(String executable, List<String> args) {
        if (!javaQuotes(executable)) {
            return false;
        }
        for (String arg : args) {
            if (javaQuotes(arg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether cmd would remove the quotes around a path that Java quotes, as {@link #javaQuotes}
     * says. Of the characters that make it do so, only those in {@link #CMD_UNQUOTES_PATH_WITH}
     * pass {@link #firstUnsafeForCmd}.
     */
    static boolean cmdUnquotesPath(String executable) {
        if (!javaQuotes(executable)) {
            return false;
        }
        for (int i = 0; i < executable.length(); i++) {
            if (CMD_UNQUOTES_PATH_WITH.indexOf(executable.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * The first argument that holds a double quote, or null. On Windows, Java joins the arguments
     * into one command line and does not escape a double quote inside an argument, so hog would
     * read such a value as more arguments, such as an extra {@code --host}. A Windows path can't
     * hold a double quote, so only a value such as the release version can.
     */
    static String firstWithQuote(List<String> args) {
        for (String arg : args) {
            if (arg.indexOf('"') >= 0) {
                return arg;
            }
        }
        return null;
    }

    /**
     * The first of {@code executable} and {@code args} that cmd would not pass through unchanged,
     * or null when all are safe. Java quotes an argument with spaces, but cmd still reads operators such as {@code &}
     * and {@code |}, expands {@code %VAR%}, and ends the command at a line break. Parentheses are
     * allowed, because they start no command, and versions such as {@code 1.0(5)} hold them. The
     * Gradle plugin uses the same characters.
     */
    static String firstUnsafeForCmd(String executable, List<String> args) {
        List<String> values = new ArrayList<>(args);
        values.add(0, executable);
        for (String value : values) {
            for (int i = 0; i < value.length(); i++) {
                if (CMD_UNSAFE_CHARACTERS.indexOf(value.charAt(i)) >= 0) {
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * The PATH for the hog process, with hog's directory and node's directory first when PATH lacks
     * them. An npm install of hog is a {@code #!/usr/bin/env node} launcher, and a build started
     * from an IDE may have neither the launcher's directory nor node on its PATH. Returns null when
     * the PATH needs no change.
     */
    static String launcherPath(
            String executable,
            Map<String, String> environment,
            File home,
            boolean isWindows,
            List<File> knownNodeLocations) {
        String path = variable(environment, "PATH", isWindows);
        List<String> onPath =
                path == null ? new ArrayList<>() : Arrays.asList(path.split(File.pathSeparator));
        List<String> missing = new ArrayList<>();
        File executableFile = new File(executable);
        if (executableFile.isAbsolute() && executableFile.getParent() != null) {
            missing.add(executableFile.getParent());
        }
        File node = resolveNode(environment, home, isWindows, knownNodeLocations);
        if (node != null) {
            missing.add(node.getParent());
        }
        missing.removeAll(onPath);
        if (missing.isEmpty()) {
            return null;
        }

        List<String> entries = new ArrayList<>(new LinkedHashSet<>(missing));
        if (path != null && !path.isEmpty()) {
            entries.add(path);
        }
        return String.join(File.pathSeparator, entries);
    }

    /** node on PATH, else (outside Windows) in nvm, Homebrew and the other common locations. */
    static File resolveNode(
            Map<String, String> environment,
            File home,
            boolean isWindows,
            List<File> knownLocations) {
        File onPath = findOnPath(isWindows ? "node.exe" : "node", environment, isWindows);
        if (onPath != null || isWindows) {
            return onPath;
        }

        List<File> candidates = knownLocations;
        if (candidates == null) {
            candidates = new ArrayList<>(nvmBinaries(home, "node"));
            candidates.add(new File("/usr/local/bin/node"));
            candidates.add(new File("/opt/homebrew/bin/node"));
            candidates.add(new File(home, ".local/bin/node"));
        }
        File node = firstRunnable(candidates, false);
        return node != null ? node.getAbsoluteFile() : null;
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * Why the hog that printed {@code version} for {@code --version} is too old to upload JVM
     * sources, or null when it is {@link #MIN_HOG_VERSION} or newer. A prerelease suffix is
     * ignored, and a line that holds no version counts as too old.
     */
    static String versionProblem(String version) {
        return versionProblem(version, false);
    }

    /**
     * As {@link #versionProblem(String)}, and with {@code withMapping}, why that hog can't upload a
     * ProGuard mapping with the sources.
     */
    static String versionProblem(String version, boolean withMapping) {
        String minimum = withMapping ? MIN_HOG_VERSION_FOR_MAPPING : MIN_HOG_VERSION;
        List<Long> found = versionNumbers(version);
        if (found != null && compareVersions(found, versionNumbers(minimum)) >= 0) {
            return null;
        }
        return "hog "
                + (version.isEmpty() ? "with no version" : version)
                + " is too old to upload JVM sources"
                + (withMapping ? " with a ProGuard mapping" : "")
                + ". Run `hog upgrade` to get "
                + minimum
                + " or newer.";
    }

    /** Whether {@code line} is the version that {@code hog --version} prints. */
    static boolean isVersion(String line) {
        return VERSION.matcher(line.trim()).find();
    }

    private static List<Long> versionNumbers(String version) {
        Matcher matcher = VERSION.matcher(version.trim());
        if (!matcher.find()) {
            return null;
        }
        return versionParts(matcher.group(1) + "." + matcher.group(2) + "." + matcher.group(3));
    }

    static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /** The Windows folder, as the SystemRoot variable names it, or null when it is not set. */
    static String systemRoot(Map<String, String> environment, boolean isWindows) {
        return variable(environment, "SystemRoot", isWindows);
    }

    /** The PATH key of {@code environment}. Windows spells it Path, and is case-insensitive. */
    static String pathKey(Map<String, String> environment, boolean isWindows) {
        return key(environment, "PATH", isWindows);
    }

    // Windows variable names are case-insensitive, and Java keeps whichever case the system used.
    private static String key(Map<String, String> environment, String name, boolean isWindows) {
        for (String key : environment.keySet()) {
            if (isWindows ? key.equalsIgnoreCase(name) : key.equals(name)) {
                return key;
            }
        }
        return name;
    }

    private static String variable(Map<String, String> environment, String name, boolean isWindows) {
        return environment.get(key(environment, name, isWindows));
    }

    private static List<String> pathEntries(String path, boolean isWindows) {
        List<String> entries = new ArrayList<>();
        for (String dir : path.split(File.pathSeparator)) {
            // Windows allows a quoted PATH entry, such as "C:\Program Files\nodejs".
            if (isWindows && dir.length() >= 2 && dir.startsWith("\"") && dir.endsWith("\"")) {
                dir = dir.substring(1, dir.length() - 1);
            }
            if (!dir.isEmpty()) {
                entries.add(dir);
            }
        }
        return entries;
    }

    private static File findOnPath(String name, Map<String, String> environment, boolean isWindows) {
        String path = variable(environment, "PATH", isWindows);
        if (path == null) {
            return null;
        }
        for (String dir : pathEntries(path, isWindows)) {
            File candidate = new File(dir, name);
            if (isRunnable(candidate, isWindows)) {
                return candidate;
            }
        }
        return null;
    }

    private static File firstRunnable(List<File> candidates, boolean isWindows) {
        for (File candidate : candidates) {
            if (isRunnable(candidate, isWindows)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isRunnable(File file, boolean isWindows) {
        return file.isFile() && (isWindows || file.canExecute());
    }

    /**
     * {@code bin/<name>} of each node version that nvm installed, in {@code ~/.nvm} and in
     * Homebrew's nvm, newest version first. npm installs global packages such as hog there too.
     */
    static List<File> nvmBinaries(File home, String name) {
        List<File> roots = new ArrayList<>();
        roots.add(new File(home, ".nvm/versions/node"));
        File[] cellars = new File("/opt/homebrew/Cellar/nvm").listFiles();
        if (cellars != null) {
            for (File cellar : cellars) {
                roots.add(new File(cellar, "versions/node"));
            }
        }

        List<File> binaries = new ArrayList<>();
        for (File root : roots) {
            File[] versions = root.listFiles();
            if (versions == null) {
                continue;
            }
            List<File> sorted = new ArrayList<>(Arrays.asList(versions));
            sorted.sort(
                    (a, b) -> compareVersions(versionParts(b.getName()), versionParts(a.getName())));
            for (File version : sorted) {
                binaries.add(new File(version, "bin/" + name));
            }
        }
        return binaries;
    }

    private static List<Long> versionParts(String name) {
        List<Long> parts = new ArrayList<>();
        for (String part : name.split("\\D+")) {
            if (!part.isEmpty()) {
                try {
                    parts.add(Long.parseLong(part));
                } catch (NumberFormatException e) {
                    parts.add(Long.MAX_VALUE);
                }
            }
        }
        return parts;
    }

    private static int compareVersions(List<Long> a, List<Long> b) {
        for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
            int cmp = Long.compare(i < a.size() ? a.get(i) : 0L, i < b.size() ? b.get(i) : 0L);
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }
}
