# posthog-maven-plugin

Uploads your application's Java and Kotlin sources to PostHog, so error tracking shows the source code around each frame of the exceptions your app captures.

On each CI build, the `upload-sources` goal runs [hog](https://github.com/PostHog/posthog/tree/master/hog), PostHog's command line, as `hog error-tracking process --kind jvm`. hog bundles the sources, uploads them under an id derived from their content, and writes that id and the id of the build's release into `posthog-meta.properties` in the classes directory, so it is packaged with your classes. At startup, [`posthog-server`](../posthog-server) reads the file. It sends the first id on every exception frame, and PostHog looks up the uploaded sources by it. It sends the release id with every exception, and PostHog reports that release. Other events don't carry it.

A build of unchanged code reuses the existing upload and sends no source files, also in a new release. Changed code gets a new id and a new upload. A generated source that holds the time of the build changes on every build, so turn that time off, as `-Amapstruct.suppressGeneratorTimestamp=true` does for MapStruct mappers. The goal rewrites or deletes the file on every build, so it always matches the code that was compiled and the release it belongs to.

## Requirements

- [hog](https://github.com/PostHog/posthog/tree/master/hog) 1.1.0 or newer, or 1.2.0 or newer for an [obfuscated build](#obfuscated-builds). Before the upload, the plugin runs `hog --version`, and skips the upload with a warning when it finds posthog-cli or an older hog. Install hog with `curl -fsSL https://releases.posthog.com/hog/install.sh | sh`, `brew install posthog/tap/hog` or `npm install -g hog`, or on Windows with `irm https://releases.posthog.com/hog/install.ps1 | iex`. Update an older hog with `hog upgrade`.
- `posthog-server` 2.30.0 or newer, which reads `posthog-meta.properties`, and no `releaseIdentifier` set in code (an explicit value wins over the file).
- PostHog credentials with error tracking write access, for the upload. See [Credentials](#credentials).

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

hog reads sources as UTF-8, and shows a replacement character for each byte that isn't valid UTF-8. When `project.build.sourceEncoding` or the compiler's `encoding` names another encoding, the plugin uploads UTF-8 copies of the Java sources from `target/posthog/utf8-sources`, so their non-ASCII characters show. A file that is valid UTF-8 already, such as one from another module, is copied as it is.

### Obfuscated builds

When ProGuard or R8 obfuscates the jar, set `proguardMapping` to the mapping it writes with `-printmapping`. The goal uploads the mapping with the sources, so PostHog deobfuscates each frame before it shows its code. ProGuard rewrites the jar after Maven packages it, so the goal must run after ProGuard. Bind it to the `package` phase, and declare this plugin after the plugin that runs ProGuard. The goal then writes `posthog-meta.properties` into `proguardJar`, the jar ProGuard wrote, instead of the classes directory. A goal bound to an earlier phase fails the build. A mapping older than the compiled classes comes from an earlier build, which means the goal ran before ProGuard, so the goal skips the upload, or fails a required one.

```xml
<plugin>
  <groupId>com.posthog</groupId>
  <artifactId>posthog-maven-plugin</artifactId>
  <version>0.1.0</version>
  <executions>
    <execution>
      <phase>package</phase>
      <goals>
        <goal>upload-sources</goal>
      </goals>
      <configuration>
        <!-- proguard-maven-plugin writes the mapping here, and replaces the project's jar unless its outjar is set. -->
        <proguardMapping>${project.build.directory}/proguard_map.txt</proguardMapping>
      </configuration>
    </execution>
  </executions>
</plugin>
```

Keep the line numbers with `-keepattributes SourceFile,LineNumberTable`, with or without `-renamesourcefileattribute SourceFile`. Without line numbers, PostHog shows the original names but no code. The SDK's `inAppIncludes` matches the obfuscated class names, so leave it empty, which marks every frame outside the JVM and common frameworks as in-app.

### Releases

Each build belongs to a release, and its exceptions are attributed to it. The release name defaults to the artifact id, and the version defaults to the current git commit: hog reads it from the repository, or from the CI environment on GitHub Actions. So every deployed commit is its own release, even when the project version stays at `0.0.1-SNAPSHOT`. A build with no git commit, such as a Docker build that copies only the sources, has no release unless you set `releaseVersion`. Its exceptions still show source code.

Every build that uploads creates its release, also a build of a pull request. To keep your releases to what you deploy, pass `-Dposthog.skip=true` in CI jobs that don't deploy.

### Credentials

hog reads them from the environment, from a dotenv file, from the CI job's OIDC token, or from `hog auth login`. See [hog's credentials](https://github.com/PostHog/posthog/tree/master/hog#credentials) for the OIDC setup, which needs no stored key.

- `HOG_HOST`: your PostHog app host, for example `https://us.posthog.com`
- `HOG_PROJECT_ID`: your project id
- `HOG_PERSONAL_API_KEY`: a personal API key with error tracking write access

To use a dotenv file, set `<dotenvFile>.env</dotenvFile>` or pass `-Dposthog.dotenvFile=.env`. The plugin passes it to hog as `HOG_DOTENV_FILE`. A relative path resolves against the module directory, so in a multi-module build set `<dotenvFile>${maven.multiModuleProjectDirectory}/.env</dotenvFile>` for a file in the top directory.

### When it uploads

By default, only a CI build uploads. A build counts as CI when the `CI` environment variable is set, as GitHub Actions, GitLab CI, CircleCI, Bitbucket Pipelines and most other services set it, or when it runs on Jenkins, Azure Pipelines, TeamCity or AWS CodeBuild. A local build skips the upload, so it doesn't upload work in progress or need the network. An offline build (`mvn -o`) skips it too, and fails when the upload is required.

In a multi-module build, a module is a library when another module of the build depends on it and runs the goal too, and the library skips the upload. The SDK reads the first `posthog-meta.properties` on the classpath, so a library's file could replace the application's. A module that depends on the application and doesn't upload, such as one for integration tests or a distribution, leaves the application uploading. A library that runs the goal in a build without its application, such as `mvn -pl billing deploy` or a build of its own repository, puts its file into its jar. So run the goal only in the application module, and add the library's source directories to its `additionalSourceRoots`:

```xml
<configuration>
  <additionalSourceRoots>
    <additionalSourceRoot>${project.basedir}/../billing/src/main/java</additionalSourceRoot>
  </additionalSourceRoots>
</configuration>
```

When the upload can't run, the plugin warns and the build continues. That happens when hog is missing or too old to upload JVM sources, the credentials are missing, or the upload fails, for example because PostHog can't be reached. That build ships no id, so its exceptions show no source code. Every build also deletes the `posthog-meta.properties` an earlier build left behind, and hog writes a new one only after a successful upload, so the app never reports an id that belongs to other code.

### Requiring the upload

In the build that deploys your application, set `<requireUpload>true</requireUpload>` or pass `-Dposthog.requireUpload=true`. That build uploads wherever it runs, also outside CI, for example in a Dockerfile, and each of the problems above fails it instead of shipping a build without source code. A configured source root that doesn't exist fails it too.

Set it in the application module, not in a parent POM that library modules share: it also makes a library module upload.

## Parameters

| Parameter | User property | Default | Description |
|---|---|---|---|
| `skip` | `posthog.skip` | `false` | Skip the upload. |
| `requireUpload` | `posthog.requireUpload` | `false` | Upload from every build, also outside CI and in library modules, and fail the build when the upload can't run. |
| `hogExecutable` | `posthog.hogExecutable` | found automatically | Path to hog, relative to the project directory. Without it, the plugin checks `PATH`, then `~/.local/bin`, nvm, `/usr/local/bin` and `/opt/homebrew/bin`, then `node_modules/.bin` in the project directory and its parent, as the PostHog Android Gradle plugin does. On Windows, it checks `PATH` as cmd does, then `~/.local/bin/hog.exe`, and runs the binary of the npm package behind `hog.cmd`. |
| `dotenvFile` | `posthog.dotenvFile` | none | A dotenv file hog reads credentials from. |
| `releaseName` | `posthog.releaseName` | `${project.artifactId}` | The release the build belongs to. |
| `releaseVersion` | `posthog.releaseVersion` | the git commit | The version of that release. Set it to `${project.version}` if you bump the project version on every release. |
| `sourceRoots` | none | the project's compile source roots, plus the `<sourceDirs>` of `kotlin-maven-plugin` | The directories to upload. Setting it replaces the default. |
| `additionalSourceRoots` | none | none | More directories to upload with `sourceRoots`, such as those of other modules. |
| `proguardMapping` | `posthog.proguardMapping` | none | The ProGuard or R8 mapping of an obfuscated build. See [Obfuscated builds](#obfuscated-builds). |
| `proguardJar` | `posthog.proguardJar` | `${project.build.directory}/${project.build.finalName}.jar` | The jar ProGuard writes, which gets `posthog-meta.properties` when `proguardMapping` is set. |

hog uploads only `.java` and `.kt` files from these directories. It keys each file by the package it declares, and skips hidden folders, `node_modules`, test source sets such as `src/test`, `build`, `target` and `out` folders next to a build file or `src` folder, and files over 1 MiB. The plugin passes these folders to hog, so the `ignore` globs of `errorTracking.sources` in `posthog.json` don't apply.

## What it doesn't cover yet

- The SDK sends one id, the one in the application's `posthog-meta.properties`. Frames from other modules show source code only when their sources are in that upload, and frames from a library built somewhere else show none.
- GraalVM native images don't include `posthog-meta.properties` unless you register it as a resource.
