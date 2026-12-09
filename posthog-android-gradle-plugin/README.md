# PostHog Gradle plugins

This build publishes two Gradle plugins in one artifact, `com.posthog:posthog-android-gradle-plugin`:

- `com.posthog.android`, for Android apps. See the [Android docs](https://posthog.com/docs/libraries/android).
- `com.posthog.jvm`, for server JVM applications, described below.

## com.posthog.jvm

Uploads your application's Java and Kotlin sources to PostHog, so error tracking shows the source code around each frame of the exceptions your app captures.

The `uploadPostHogJvmSources` task runs [`hog`](https://github.com/PostHog/posthog/tree/master/hog), PostHog's command line, as `hog error-tracking process <source folders> --kind jvm --meta-out <folder>`. hog bundles the sources, uploads them under an id derived from their content, and writes that id and the id of the build's release into `posthog-meta.properties`. The plugin adds the file to the outputs of the `main` source set, so every archive of the application carries it: `jar`, `bootJar`, `shadowJar`, `war`, and the application distribution. For a Jib image, set `jib { containerizingMode = "packaged" }`: Jib's default exploded mode copies only the classes and resources directories, and the plugin warns when it finds that mode. At startup, [`posthog-server`](../posthog-server) reads the file. It sends the first id on every exception frame, and PostHog looks up the uploaded sources by it. It sends the release id with every exception, and PostHog reports that release. Other events don't carry it.

A build of unchanged code reuses the existing upload and sends no source files, also in a new release. Changed code gets a new id and a new upload. A generated source that holds the time of the build changes on every build, so turn that time off, as `-Amapstruct.suppressGeneratorTimestamp=true` does for MapStruct mappers. The task rewrites or deletes the file on every build, so it always matches the code that was compiled and the release it belongs to.

### Requirements

- [`hog`](https://github.com/PostHog/posthog/tree/master/hog) 1.1.0 or newer, or 1.2.0 or newer for an [obfuscated build](#obfuscated-builds), installed with `npm install --save-dev hog`, `brew install posthog/tap/hog`, `curl -fsSL https://releases.posthog.com/hog/install.sh | sh`, or on Windows `irm https://releases.posthog.com/hog/install.ps1 | iex`. In GitHub Actions, the `PostHog/setup-hog` action installs it. The task checks `hog --version` before the upload, and skips the upload with an older hog, or with `posthog-cli`, which can't upload JVM sources. Run `hog upgrade` to update hog.
- `posthog-server` 2.30.0 or newer, which reads `posthog-meta.properties`, and no `releaseIdentifier` set in code (an explicit value wins over the file).
- PostHog credentials with error tracking write access, for the upload. See [Credentials](#credentials).
- Gradle 8.12 or newer, with the `java` plugin or a plugin that applies it, such as `org.jetbrains.kotlin.jvm` or `org.springframework.boot`.
- Gradle running on Java 17 or newer. The application can still compile for an older Java version, for example with a toolchain or `options.release`.

### Usage

The plugin is published to Maven Central, so list it in the plugin repositories:

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
```

Then apply it in the module that builds the application, not in the libraries it uses:

```kotlin
// build.gradle.kts
plugins {
    kotlin("jvm") version "2.1.21"
    id("com.posthog.jvm") version "1.10.0"
}
```

The upload task runs after `compileJava`, and every task that takes the `main` output runs it, such as `build`, `jar`, `bootJar`, `test` and `run`. Only a CI build uploads by default, as described in [When it uploads](#when-it-uploads).

The upload includes the `main` source set and the sources that annotation processors such as MapStruct generate. hog walks each folder and keys every file by the package it declares. It leaves out hidden folders, `node_modules`, test source sets and build output folders, skips a file over 1 MiB with a warning, and shows a replacement character for each byte that isn't valid UTF-8. The plugin passes whole folders to hog, so a file the source set excludes is uploaded too, and the `ignore` globs of `errorTracking.sources` in `posthog.json` don't apply. When `compileJava` reads Java sources in another encoding, set with `options.encoding` or the JVM's default when that is unset, the plugin uploads UTF-8 copies, so non-ASCII characters show correctly. Line numbers stay the same, and a file that is valid UTF-8 already is copied as it is.

On Windows, a `hog.exe` runs directly. For the `hog.cmd` launcher that a global npm install puts on `PATH`, the plugin runs the `hog.exe` of the npm package behind it. Any other launcher runs through `cmd`, which then looks for the programs the launcher starts, such as `node`, on `PATH` only and not in the project directory. The plugin refuses arguments that `cmd` would change, such as a release version with `&` and no space, or a path with `%NAME%` in it, and asks you to install `hog.exe` or point `hogExecutable` at it. The plugin doesn't look in `node_modules` on Windows, so after `npm install --save-dev hog`, set `hogExecutable`.

### Obfuscated builds

When ProGuard or R8 obfuscates the jar, name the task that runs it, the mapping it writes and the jar it writes. The upload then runs after that task and uploads the mapping with the sources, so PostHog deobfuscates each frame before it shows its code. ProGuard reads the jar after the upload would normally run, so the plugin writes `posthog-meta.properties` into the jar ProGuard wrote instead of the `main` output.

```kotlin
posthog {
    proguardTask = "proguard"
    proguardMapping = layout.buildDirectory.file("proguard/mapping.txt")
    proguardJar = layout.buildDirectory.file("libs/app-obfuscated.jar")
}
```

Running the ProGuard task runs the upload after it. The upload changes the jar ProGuard wrote, so Gradle runs ProGuard again on the next build, also when nothing else changed. A task that reads the obfuscated jar, such as one that copies it into a Docker image, must also run after `uploadPostHogJvmSources`, so add `dependsOn("uploadPostHogJvmSources")` to it.

Keep the line numbers with `-keepattributes SourceFile,LineNumberTable`, with or without `-renamesourcefileattribute SourceFile`. Without line numbers, PostHog shows the original names but no code. The SDK's `inAppIncludes` matches the obfuscated class names, so leave it empty, which marks every frame outside the JVM and common frameworks as in-app.

### Releases

Each build belongs to a release, and its exceptions are attributed to it. The release name defaults to the project name, and the version defaults to the current git commit: hog reads it from the repository, or from the CI environment. So every deployed commit is its own release. A build with no git commit, such as a Docker build that copies only the sources, has no release unless you set `releaseVersion`. Its exceptions still show source code.

Every build that uploads creates its release, also a build of a pull request. To keep your releases to what you deploy, pass `-Pposthog.skip=true` in CI jobs that don't deploy.

### Credentials

hog reads them from the environment, from a dotenv file, from the CI job's OIDC token after `hog ci setup`, or from `hog auth login`:

- `HOG_HOST`: your PostHog app host, for example `https://us.posthog.com`
- `HOG_PROJECT_ID`: your project id
- `HOG_PERSONAL_API_KEY`: a personal API key with error tracking write access

To use a dotenv file, set the Gradle property `posthog.dotenvFile`, for example `posthog.dotenvFile=.env` in `gradle.properties`. A relative path resolves against the root project, and the plugin passes it to hog as `HOG_DOTENV_FILE`.

### When it uploads

By default, only a CI build uploads. A build counts as CI when the `CI` environment variable is set, as GitHub Actions, GitLab CI, CircleCI, Bitbucket Pipelines and most other services set it, or when it runs on Jenkins, Azure Pipelines, TeamCity or AWS CodeBuild. A local build skips the upload, so it doesn't upload work in progress or need the network. An offline build (`--offline`) skips it too, and fails when the upload is required.

A project that applies `java-library` is a library, and it skips the upload, unless it also applies a plugin that packages an application, such as `application`, `org.springframework.boot`, `war` or Shadow. The SDK reads the first `posthog-meta.properties` on the classpath, so a library's file could replace the application's. Apply the plugin in the application module, and add the library's source directories to its `additionalSourceDirs`.

When the upload can't run, the task warns and the build continues. That happens when hog is missing or older than 1.1.0, when the build finds only `posthog-cli`, when hog finds no credentials, or when the upload fails, for example because PostHog can't be reached. That build ships no id, so its exceptions show no source code. Every build also deletes the `posthog-meta.properties` an earlier build left behind, so the app never reports an id that belongs to other code.

### Requiring the upload

In the build that deploys your application, set `requireUpload` or pass `-Pposthog.requireUpload=true`. That build uploads wherever it runs, also outside CI, for example in a Dockerfile, and each of the problems above fails it instead of shipping a build without source code.

To turn the upload off, set `skip` or pass `-Pposthog.skip=true`. Don't exclude the task with `-x`: an excluded task can't delete the file an earlier build left behind.

### Options

```kotlin
posthog {
    requireUpload = true
}
```

| Option | Gradle property | Default | Description |
|---|---|---|---|
| `skip` | `posthog.skip` | `false` | Skip the upload. |
| `requireUpload` | `posthog.requireUpload` | `false` | Upload from every build, also outside CI and in a `java-library` project, and fail the build when the upload can't run. |
| `releaseName` | `posthog.releaseName` | the project name | The release the build belongs to. |
| `releaseVersion` | `posthog.releaseVersion` | the git commit | The version of that release. Set it to `project.version.toString()` if you bump the project version on every release. |
| `hogExecutable` | `posthog.hogExecutable` | found automatically | Path to `hog`, relative to the project. Without it, or when it is blank, the plugin checks `PATH`, the common install locations, then, outside Windows, the root project's `node_modules`. |
| `additionalSourceDirs` | none, set it in the build script | none | More source directories to upload with the `main` source set. The task warns about a directory that doesn't exist. |
| `proguardTask` | none, set it in the build script | none | The task that runs ProGuard or R8 on the jar. See [Obfuscated builds](#obfuscated-builds). |
| `proguardMapping` | none, set it in the build script | none | The mapping that task writes. |
| `proguardJar` | none, set it in the build script | none | The jar that task writes, which gets `posthog-meta.properties`. |

### What it doesn't cover yet

- The SDK sends one id, the one in the application's `posthog-meta.properties`. Frames from other modules show source code only when their sources are in that upload, and frames from a library built somewhere else show none.
- Java and Kotlin files only. Groovy and Scala sources are not uploaded.
- GraalVM native images don't include `posthog-meta.properties` unless you register it as a resource.
