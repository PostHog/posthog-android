# posthog-maven-plugin

Uploads your application's Java and Kotlin sources to PostHog, so error tracking shows the source code around each frame of the exceptions your app captures.

On each CI build, the `upload-sources` goal runs [`posthog-cli`](https://github.com/PostHog/posthog/tree/master/cli) `jvm upload`. The CLI bundles the sources, uploads them under an id derived from their content, and writes that id and the id of the build's release into `posthog-meta.properties` in the classes directory, so it is packaged with your classes. At startup, [`posthog-server`](../posthog-server) reads the file. It sends the first id on every exception frame, and PostHog looks up the uploaded sources by it. It sends the release id with every exception, and PostHog reports that release.

A build of unchanged code reuses the existing upload and sends no source files, also in a new release. Changed code gets a new id and a new upload. The goal rewrites or deletes the file on every build, so it always matches the code that was compiled and the release it belongs to.

## Requirements

- [`posthog-cli`](https://github.com/PostHog/posthog/tree/master/cli) with the `jvm upload` command, installed with `npm install -g @posthog/cli`, `brew install posthog/tap/posthog-cli`, or the install script.
- `posthog-server` with `posthog-meta.properties` support, and no `releaseIdentifier` set in code (an explicit value wins over the file).
- A personal API key with error tracking write access, for the upload.

## Usage

```xml
<build>
  <plugins>
    <plugin>
      <groupId>com.posthog</groupId>
      <artifactId>posthog-maven-plugin</artifactId>
      <version>0.1.0</version>
      <executions>
        <execution>
          <goals>
            <goal>upload-sources</goal>
          </goals>
        </execution>
      </executions>
    </plugin>
  </plugins>
</build>
```

The goal binds to the `process-classes` phase. It runs after compilation, so the upload includes the sources that annotation processors such as MapStruct generate, and `mvn package` uploads before it packages. A command that stops before that phase uploads nothing: run `mvn package jib:build` or `mvn process-classes jib:build`, not `mvn compile jib:build`.

`posthog-cli` reads sources as UTF-8. When `project.build.sourceEncoding` or the compiler's `encoding` names another encoding, the plugin uploads UTF-8 copies of the Java sources from `target/posthog/utf8-sources`.

### Releases

Each build belongs to a release, and its exceptions are attributed to it. The release name defaults to the artifact id, and the version defaults to the current git commit: `posthog-cli` reads it from the repository, or from the CI environment on GitHub Actions. So every deployed commit is its own release, even when the project version stays at `0.0.1-SNAPSHOT`. A build with no git commit, such as a Docker build that copies only the sources, has no release unless you set `releaseVersion`. Its exceptions still show source code.

Every build that uploads creates its release, also a build of a pull request. To keep your releases to what you deploy, pass `-Dposthog.skip=true` in CI jobs that don't deploy.

### Credentials

`posthog-cli` reads them from the environment, from a dotenv file, or from `posthog-cli login`:

- `POSTHOG_CLI_HOST`: your PostHog app host, for example `https://us.posthog.com`
- `POSTHOG_CLI_PROJECT_ID`: your project id
- `POSTHOG_CLI_API_KEY`: a personal API key with error tracking write access

To use a dotenv file, set `<dotenvFile>.env</dotenvFile>` or pass `-Dposthog.dotenvFile=.env`.

### When it uploads

By default, only a CI build uploads. A build counts as CI when the `CI` environment variable is set, as GitHub Actions, GitLab CI, CircleCI, Bitbucket Pipelines and most other services set it, or when it runs on Jenkins, Azure Pipelines, TeamCity or AWS CodeBuild. A local build skips the upload, so it doesn't upload work in progress or need the network. An offline build (`mvn -o`) skips it too.

In a multi-module build, a module that another module of the build depends on is a library, and it skips the upload. The SDK reads the first `posthog-meta.properties` on the classpath, so a library's file could replace the application's. Run the goal in the application module, and add the library's source directories to its `additionalSourceRoots`:

```xml
<configuration>
  <additionalSourceRoots>
    <additionalSourceRoot>${project.basedir}/../billing/src/main/java</additionalSourceRoot>
  </additionalSourceRoots>
</configuration>
```

When the upload can't run, the plugin warns and the build continues. That happens when `posthog-cli` is missing or too old to have `jvm upload`, the credentials are missing, or the upload fails, for example because PostHog can't be reached. That build ships no id, so its exceptions show no source code. Every build also deletes the `posthog-meta.properties` an earlier build left behind, so the app never reports an id that belongs to other code.

### Requiring the upload

In the build that deploys your application, set `<requireUpload>true</requireUpload>` or pass `-Dposthog.requireUpload=true`. That build uploads wherever it runs, also outside CI, for example in a Dockerfile, and each of the problems above fails it instead of shipping a build without source code. A configured source root that doesn't exist fails it too.

Set it in the application module, not in a parent POM that library modules share: it also makes a library module upload.

## Parameters

| Parameter | User property | Default | Description |
|---|---|---|---|
| `skip` | `posthog.skip` | `false` | Skip the upload. |
| `requireUpload` | `posthog.requireUpload` | `false` | Upload from every build, also outside CI and in library modules, and fail the build when the upload can't run. |
| `cliExecutable` | `posthog.cliExecutable` | found automatically | Path to `posthog-cli`, relative to the project directory. Without it, the plugin checks `~/.posthog/posthog-cli`, then `PATH`, then Homebrew, `~/.cargo/bin`, `~/.local/bin` and nvm. On Windows, it runs `posthog-cli.exe` from `PATH`, or the binary of the npm package behind `posthog-cli.cmd`. |
| `dotenvFile` | `posthog.dotenvFile` | none | A dotenv file `posthog-cli` reads credentials from. |
| `releaseName` | `posthog.releaseName` | `${project.artifactId}` | The release the build belongs to. |
| `releaseVersion` | `posthog.releaseVersion` | the git commit | The version of that release. Set it to `${project.version}` if you bump the project version on every release. |
| `sourceRoots` | none | the project's compile source roots, plus the `<sourceDirs>` of `kotlin-maven-plugin` | The directories to upload. Setting it replaces the default. |
| `additionalSourceRoots` | none | none | More directories to upload with `sourceRoots`, such as those of other modules. |

The plugin uploads only `.java` and `.kt` files from these directories.

## What it doesn't cover yet

- The SDK sends one id, the one in the application's `posthog-meta.properties`. Frames from other modules show source code only when their sources are in that upload, and frames from a library built somewhere else show none.
- GraalVM native images don't include `posthog-meta.properties` unless you register it as a resource.
