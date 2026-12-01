# PostHog Gradle plugins

This build publishes two Gradle plugins in one artifact, `com.posthog:posthog-android-gradle-plugin`:

- `com.posthog.android`, for Android apps. See the [Android docs](https://posthog.com/docs/libraries/android).
- `com.posthog.jvm`, for server JVM applications, described below.

## com.posthog.jvm

Uploads your application's Java and Kotlin sources to PostHog, so error tracking shows the source code around each frame of the exceptions your app captures.

The `uploadPostHogJvmSources` task runs [`posthog-cli`](https://github.com/PostHog/posthog/tree/master/cli) `jvm upload`. The CLI bundles the sources, uploads them under an id derived from their content, and writes that id and the id of the build's release into `posthog-meta.properties`. The plugin adds the file to the outputs of the `main` source set, so every archive of the application carries it: `jar`, `bootJar`, `shadowJar`, `war`, and the application distribution. For a Jib image, set `jib { containerizingMode = "packaged" }`: Jib's default exploded mode copies only the classes and resources directories, and the plugin warns when it finds that mode. At startup, [`posthog-server`](../posthog-server) reads the file. It sends the first id on every exception frame, and PostHog looks up the uploaded sources by it. It sends the release id with every exception, and PostHog reports that release.

A build of unchanged code reuses the existing upload and sends no source files, also in a new release. Changed code gets a new id and a new upload. The task rewrites or deletes the file on every build, so it always matches the code that was compiled and the release it belongs to.

### Requirements

- [`posthog-cli`](https://github.com/PostHog/posthog/tree/master/cli), installed with `npm install -g @posthog/cli`, `brew install posthog/tap/posthog-cli`, or the install script.
- `posthog-server` with `posthog-meta.properties` support, and no `releaseIdentifier` set in code (an explicit value wins over the file).
- A personal API key with error tracking write access, for the upload.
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
    id("com.posthog.jvm") version "1.9.0"
}
```

The upload task runs after `compileJava`, and every task that takes the `main` output runs it, such as `build`, `jar`, `bootJar`, `test` and `run`. Only a CI build uploads by default, as described in [When it uploads](#when-it-uploads).

The upload includes the `main` source set and the sources that annotation processors such as MapStruct generate. When `compileJava` reads Java sources in an encoding other than UTF-8 (`options.encoding`), the plugin uploads UTF-8 copies, so non-ASCII characters show correctly. Line numbers stay the same.

On Windows, the plugin runs `posthog-cli.exe`, also when `npm` installed only a `posthog-cli.cmd` launcher. If it can only run the launcher, which goes through `cmd`, it refuses arguments that `cmd` would change, such as a path or release version with `&` or `%` in it, and asks you to install `posthog-cli.exe` or point `cliExecutable` at it.

### Releases

Each build belongs to a release, and its exceptions are attributed to it. The release name defaults to the project name, and the version defaults to the current git commit: `posthog-cli` reads it from the repository, or from the CI environment on GitHub Actions. So every deployed commit is its own release. A build with no git commit, such as a Docker build that copies only the sources, has no release unless you set `releaseVersion`. Its exceptions still show source code.

Every build that uploads creates its release, also a build of a pull request. To keep your releases to what you deploy, pass `-Pposthog.skip=true` in CI jobs that don't deploy.

### Credentials

`posthog-cli` reads them from the environment, from a dotenv file, or from `posthog-cli login`:

- `POSTHOG_CLI_HOST`: your PostHog app host, for example `https://us.posthog.com`
- `POSTHOG_CLI_PROJECT_ID`: your project id
- `POSTHOG_CLI_API_KEY`: a personal API key with error tracking write access

To use a dotenv file, set the Gradle property `posthog.dotenvFile`, for example `posthog.dotenvFile=.env` in `gradle.properties`. A relative path resolves against the root project.

### When it uploads

By default, only a CI build uploads. A build counts as CI when the `CI` environment variable is set, as GitHub Actions, GitLab CI, CircleCI, Bitbucket Pipelines and most other services set it, or when it runs on Jenkins, Azure Pipelines, TeamCity or AWS CodeBuild. A local build skips the upload, so it doesn't upload work in progress or need the network. An offline build (`--offline`) skips it too.

A project that applies `java-library` is a library, and it skips the upload, unless it also applies a plugin that packages an application, such as `application`, `org.springframework.boot`, `war` or Shadow. The SDK reads the first `posthog-meta.properties` on the classpath, so a library's file could replace the application's. Apply the plugin in the application module, and add the library's source directories to its `additionalSourceDirs`.

When the upload can't run, the task warns and the build continues. That happens when `posthog-cli` is missing or too old to have `jvm upload`, the credentials are missing, or the upload fails, for example because PostHog can't be reached. That build ships no id, so its exceptions show no source code. Every build also deletes the `posthog-meta.properties` an earlier build left behind, so the app never reports an id that belongs to other code.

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
| `cliExecutable` | `posthog.cliExecutable` | found automatically | Path to `posthog-cli`, relative to the project. Without it, or when it is blank, the plugin checks `PATH`, then the common install locations. |
| `additionalSourceDirs` | none, set it in the build script | none | More source directories to upload with the `main` source set. |

### What it doesn't cover yet

- The SDK sends one id, the one in the application's `posthog-meta.properties`. Frames from other modules show source code only when their sources are in that upload, and frames from a library built somewhere else show none.
- Java and Kotlin files only. Groovy and Scala sources are not uploaded.
- GraalVM native images don't include `posthog-meta.properties` unless you register it as a resource.
