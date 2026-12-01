---
'posthog-android-gradle-plugin': minor
---

The ProGuard mapping and native symbol uploads run hog, PostHog's new command line, when it is installed, and fall back to `posthog-cli` with the same commands as before, with a warning that posthog-cli is deprecated. hog uploads the same symbol sets to the same releases. Install it with `npm install --save-dev hog`, `brew install posthog/tap/hog`, or `curl -fsSL https://releases.posthog.com/hog/install.sh | sh`. In GitHub Actions, the `PostHog/setup-hog` action installs it.

With hog, the upload tasks pass `postHogHost`, `postHogProjectId`, `postHogApiKey` and `posthog.dotenvFile` as `HOG_HOST`, `HOG_PROJECT_ID`, `HOG_PERSONAL_API_KEY` and `HOG_DOTENV_FILE`. `postHogApiKey` is optional: without it, hog uses the CI's OIDC login from `hog ci setup` or the machine's `hog auth login`.

`POSTHOG_CLI_` variables in the build environment or the dotenv file keep working for now: the upload tasks pass each one to hog under its `HOG_` name, unless that name is already set, and warn once per build to rename it. When a build in GitHub Actions, GitLab.com or Depot CI still uploads with a personal API key, the tasks suggest switching to the job's OIDC token. The [migration guide](https://posthog.com/docs/cli/migrating) lists every rename.

`postHogExecutable` still picks the CLI: set it to `posthog-cli` to keep posthog-cli while hog is installed, or to a path, which runs as hog when the file is named `hog`.
