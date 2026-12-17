## Next

## 1.10.2

### Patch Changes

- 9ec27d9: Fix every build getting the same ProGuard map ID on AGP 9.4+ with core library desugaring, which kept crashes from being matched to their own mapping. Builds that differ only in the desugaring library version now get their own ID too. The build now fails if the mapping file is missing or empty instead of shipping an ID that can't be used.

## 1.10.1

### Patch Changes

- e43eb5a: testing release

## 1.10.0

### Minor Changes

- ac52859: `com.posthog.jvm` uploads the ProGuard or R8 mapping of an obfuscated build with its sources. Set `proguardTask`, `proguardMapping` and `proguardJar`, and the upload runs after that task and writes `posthog-meta.properties` into the obfuscated jar, so PostHog deobfuscates each frame before it shows its code. Needs hog 1.2.0 or newer.
- ac52859: Add the `com.posthog.jvm` plugin for server JVM applications. Its `uploadPostHogJvmSources` task runs `hog error-tracking process --kind jvm`, with hog 1.1.0 or newer, to upload the `main` sources and write the id they were uploaded under and the id of the build's release into `posthog-meta.properties` in the `main` output, so error tracking shows source code on the frames of exceptions `posthog-server` captures, and reports the build's release. The upload also includes the sources that annotation processors generate, and uploads UTF-8 copies of Java sources that `compileJava` reads in another encoding. By default only a CI build uploads, and not offline or in a `java-library` project, and a missing or older hog, a build that finds only `posthog-cli`, missing credentials or a failed upload only logs a warning. Set `posthog { requireUpload = true }` to upload from every build and fail it when the upload can't run, also when Gradle runs offline.

### Patch Changes

- ac52859: On Windows, when the upload tasks run the CLI through `cmd`, as they do for the `hog.cmd` launcher that npm installs, they refuse a CLI path or an argument that `cmd` would change, such as one with `&` and no space, one with `%NAME%` in it, or a CLI path with a space next to an argument with a space, instead of running it. A path with a space, such as a OneDrive folder named after a company with `&` in it, still runs, because `cmd` reads the characters inside its quotes as they are. A `hog.exe` runs directly and takes any argument. The tasks start `cmd.exe` from System32 by its full path, and run the `hog.exe` of the npm package behind a `hog.cmd` on `PATH`, or else that `hog.cmd` by its full path, so a `cmd.exe` or `hog.cmd` in the project directory never runs instead. They also set `NoDefaultCurrentDirectoryInExePath` for `cmd`, so the `node` that the npm launcher starts, and a CLI given by its bare name, come from `PATH` and never from the project directory.

## 1.9.0

### Minor Changes

- 8de0b95: The ProGuard mapping and native symbol uploads run hog, PostHog's new command line, when it is installed, and fall back to `posthog-cli` with the same commands as before, with a warning once per build that posthog-cli is deprecated. hog uploads the same symbol sets to the same releases. Install it with `npm install --save-dev hog`, `brew install posthog/tap/hog`, or `curl -fsSL https://releases.posthog.com/hog/install.sh | sh`. In GitHub Actions, the `PostHog/setup-hog` action installs it.
  
  With hog, the upload tasks pass `postHogHost`, `postHogProjectId`, `postHogApiKey` and `posthog.dotenvFile` as `HOG_HOST`, `HOG_PROJECT_ID`, `HOG_PERSONAL_API_KEY` and `HOG_DOTENV_FILE`. `postHogApiKey` is optional: without it, hog uses the CI's OIDC login from `hog ci setup` or the machine's `hog auth login`, and a `postHogHost` of `https://us.i.posthog.com` or `https://eu.i.posthog.com` becomes the matching app host that logins use. If this machine logged in with `posthog-cli login`, run `hog auth migrate`, or set `postHogExecutable = "posthog-cli"`.
  
  `POSTHOG_CLI_` variables in the build environment or the dotenv file keep working for now: the upload tasks pass each one to hog under its `HOG_` name, unless that name is already set, and warn once per build to rename it. As in posthog-cli, the key, project ID and host come from the environment when it has a key and a project ID, and otherwise from the dotenv file. When a build in GitHub Actions, GitLab.com or Depot CI still uploads with a personal API key, the tasks suggest switching to the job's OIDC token. The [migration guide](https://posthog.com/docs/cli/migrating) lists every rename.
  
  `postHogExecutable` still picks the CLI: set it to `posthog-cli` to keep posthog-cli while hog is installed, or to a path, which runs as hog when the file is named `hog`.

## 1.8.1

### Patch Changes

- 2733de8: Fix ProGuard mapping and native symbol uploads failing on Windows with `unrecognized subcommand 'cmd'`.

## 1.8.0

### Minor Changes

- 5440f25: Add shared skipOnConflict and force defaults for native symbol and ProGuard mapping uploads.

## 1.7.0

### Minor Changes

- f7e585a: Add `skipOnConflict` and `force` properties on `PostHogUploadProguardMappingsTask`. When set, the proguard mapping upload passes `--skip-on-conflict` or `--force` to `posthog-cli` (>= 0.7.12). The two properties cannot be set together.

## 1.6.0

### Minor Changes

- 79c9201: Deprecate the `posthog.releaseMode` gradle property and the upload task's `releaseMode` input. Both are ignored now, with a build-log warning: the plugin uploads the proguard mapping bound to the release it creates, which is what it did before the property existed. Remove the property to silence the warning. The `POSTHOG_RELEASE_MODE` environment variable no longer affects this upload either: the task warns when an inherited value used to select event mode, and pins `symbol-set` into the posthog-cli environment so the value cannot leave the mapping release-independent on an older CLI.
  
  Event mode only helps when two releases ship a byte-identical mapping. The map id is already a content hash, so an ordinary release that changes code gets its own symbol set and never collides with an earlier one.

## 1.5.2

### Patch Changes

- e5ffc0b: Stop publishing `org.jetbrains.kotlin:kotlin-gradle-plugin`, so your build compiles with the Kotlin version it declares — a build that relied on this plugin to supply it must now declare it itself.

## 1.5.1

### Patch Changes

- faf72aa: Resolve project-local `@posthog/cli` installations on macOS and Linux for symbol and ProGuard mapping uploads.

## 1.5.0

### Minor Changes

- 89fcfd0: Add the `posthog.releaseMode` gradle property (falling back to the `POSTHOG_RELEASE_MODE` environment variable), which selects how the uploaded proguard mapping is associated with a release. `symbol-set`, the default, is unchanged. Experimental `event` passes `--release-mode event` to `posthog-cli` (>= 0.12.0) so the mapping is uploaded release-independent, and each event resolves its own release from the `$app_namespace` / `$app_version` / `$app_build` the SDK already sends — two releases that ship the same mapping no longer both report whichever release uploaded it first. An unrecognized value fails the build instead of silently falling back.
- d67097f: Upload native (`.so`) debug symbols via `posthog-cli symbol-sets upload` (>= 0.7.32), so native crash stack traces can be symbolicated. Opt in with the new plugin extension:

  ```kotlin
  posthog {
      uploadNativeSymbols.set(true)
  }
  ```

  When enabled, a new `uploadPostHogNativeSymbols<Variant>` task reads the variant's unstripped merged native libs (NDK builds, `jniLibs`, and libraries packaged by dependencies) and runs automatically after `assemble`/`install`/`bundle` for non-debuggable variants, minified or not. Set `includeNativeSymbolSources.set(true)` to also bundle the project sources referenced by the debug info (off by default). The task can always be invoked explicitly, for any variant, without opting in.

## 1.4.0

### Minor Changes

- 3ef3756: Read PostHog CLI credentials from a dotenv file via the `posthog.dotenvFile` gradle property. Relative paths resolve against the root project, and the file reaches `posthog-cli` (>= 0.8.4) as `POSTHOG_CLI_DOTENV_FILE` on the upload tasks — no more exporting `POSTHOG_CLI_*` into the Gradle daemon's environment. Process env still wins inside the CLI, and a missing file is a warning there, not a build failure. Also settable per task via the new `postHogDotenvFile` property.

## 1.3.0

### Minor Changes

- 9e114ba: Locate posthog-cli in well-known install locations (nvm, npm global, homebrew, cargo) when it is not on the build's PATH — IDE-launched Gradle daemons don't source shell profiles, which made uploads fail from Android Studio. Mirrors the lookup in posthog-ios `upload-symbols.sh`. An explicitly configured `postHogExecutable` is still used verbatim.

## 1.2.0

### Minor Changes

- ebef906: Attach release info (`applicationId`, `versionName`, `versionCode`) to proguard mapping uploads via the new posthog-cli `--release-name`, `--release-version`, and `--build` flags.

## 1.1.0

### Minor Changes

- 1144733: Configurable executable and env for CLI task

## 1.0.4

### Patch Changes

- a5c3a78: fix duplicate map ids

## 1.0.3

### Patch Changes

- 57efb8a: test new release process

## 1.0.2 - 2025-12-03

- revert: plugin marker group id ([#339](https://github.com/PostHog/posthog-android/pull/339)).

## 1.0.1 - 2025-12-02

- fix: plugin marker group id ([#339](https://github.com/PostHog/posthog-android/pull/339)).

## 1.0.0 - 2025-12-02

- feat: proguard support ([#316](https://github.com/PostHog/posthog-android/pull/316)).

```kotlin
plugins {
    id("com.posthog.android") version "$version"
    ...
}
```
