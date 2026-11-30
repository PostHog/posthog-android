---
'posthog-android-gradle-plugin': minor
---

The ProGuard mapping and native symbol uploads run hog, PostHog's new command line, when it is installed, and fall back to `posthog-cli` with the same commands as before, with a warning that posthog-cli is deprecated. hog 1.0.0 or later uploads the same symbol sets to the same releases. Install it with `npm install --save-dev hog`, `brew install posthog/tap/hog`, or `curl -fsSL https://releases.posthog.com/hog/install.sh | sh`.

With hog, the upload tasks pass `postHogHost`, `postHogProjectId`, `postHogApiKey` and `posthog.dotenvFile` as `HOG_HOST`, `HOG_PROJECT_ID`, `HOG_PERSONAL_API_KEY` and `HOG_DOTENV_FILE`. `postHogApiKey` is optional: without it, hog uses the CI's OIDC login from `hog ci setup` or the machine's `hog auth login`. hog reads only `HOG_` variables, so rename the `POSTHOG_CLI_` variables in the build environment and in the dotenv file. The upload tasks warn about each one they find. The [migration guide](https://github.com/PostHog/posthog/blob/master/hog/MIGRATING.md) lists every rename.

`postHogExecutable` still picks the CLI: set it to `posthog-cli` to keep posthog-cli while hog is installed, or to a path, which runs as hog when the file is named `hog`.
