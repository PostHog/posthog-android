# Releasing

Releases are managed with [changesets](https://github.com/changesets/changesets).

## Creating a changeset

Before submitting a PR, create a changeset by running:

```bash
pnpm changeset
```

The CLI will prompt you to select the affected package(s) and the type of version bump (patch, minor, major).
A changeset file will be generated in the `.changeset/` directory — commit it with your PR.

## Release process

When a PR with a changeset is merged to `main`, the release workflow will automatically run on the push to `main` and:

1. Verify that every already-released package's current version on `main` is tagged (stopping before bumping if an earlier release failed post-commit without tagging), then bump versions and update changelogs in each package subfolder (e.g. `posthog/CHANGELOG.md`, `posthog-android/CHANGELOG.md`), without any release credentials
2. Upload the result as a `release-patch-<attempt>` artifact and show the version, `gradle.properties` and changelog changes in the `Prepare release` job summary
3. Run unsigned `publishToMavenLocal` checks (`CI=false`) for every changed package against the prepared patch in a separate `Dry release` job without release credentials, catching deterministic Gradle, plugin, and packaging failures before approval and before pushing any version bump to `main`
4. Wait for approval of the `Release packages` job in the protected `Release` environment
5. Apply the approved patch and commit version updates directly to `main`
6. Run signed `dryRelease*` checks and publish packages to Maven Central
7. Create Git tags and GitHub releases, collecting every untagged changelog heading since the previous published tag for that package so an earlier pre-tag publish failure cannot drop release notes

Steps 5 to 7 run in a single job, so each release needs one approval. Review the `Prepare release` job summary before approving.

If `Prepare release` stops because an existing package version on `main` has no tag, check Maven Central first. If that version is already published on Maven Central (the upload succeeded before `Tag and push` failed), push the missing tag on the version bump commit and create its GitHub release by hand instead of re-running a duplicate upload or abandoning a published version with `allow_untagged=true`, then re-run any remaining failed jobs or dispatch the blocked `Release` workflow on `main`. Otherwise, re-run the failed jobs of the earlier `Release` workflow first so that version finishes publishing instead of stranding an unpublished heading in `CHANGELOG.md`, then re-run the blocked `Release` workflow (or dispatch it on `main`). If that version is not on Maven Central, is genuinely broken, and must be abandoned, first merge a changeset for that package and then manually run `Release` via `workflow_dispatch` with `allow_untagged=true` so it bumps to a new version (its changelog entry will be folded into the next GitHub release).

If `Dry release` fails before approval, nothing has been pushed to `main`. For transient failures, re-run the failed jobs. For a code, build, or workflow fix, merge the fix to `main` and trigger the `Release` workflow manually (`workflow_dispatch` on `main`), or wait for the next merge that includes a changeset. If the release fails after approval, re-run the failed jobs. If `main` already contains the release patch, the rerun skips the commit, publishes any packages whose tags are still missing, and creates any missing GitHub releases for already-tagged packages. If the patch no longer applies to `main`, the rerun fails; use the latest release run for `main` instead.

All of this happens automatically when the PR is merged — no release label, manual tagging, or manual release creation needed!

## Failed or cancelled release

The independent [release failure notification workflow](.github/workflows/release-failure-notification.yml) checks every completed main-branch release attempt and alerts if a job failed, timed out, or was cancelled. This includes runner startup failures and cancellations with job records. It also alerts when the run failed without any failed job and the `Release packages` job never ran. The workflow still alerts if the packages are published but the released Slack notification was skipped. Once all packages are published, alerts describe follow-up problems rather than claiming the release failed.

Cancelled runs with no jobs are ignored, including superseded queued runs and manual cancellations before any job is created. A `Release packages` failure before any steps ran is also ignored when the rejection-reply step confirms an explicit rejection in the same attempt and no other job failed.

Job inspection retries transient GitHub API failures up to three times. If inspection still fails, it logs the HTTP status or error type and message, then posts a fallback alert with the overall run status and logs link so the release can be checked manually. Error diagnostics stay in the run log, not in the Slack message.

Alerts reply to the approval thread in the release approvals Slack channel. The release workflow preserves the thread timestamp in a run artifact for 30 days, independently of release approval. Failed-job reruns reuse the latest available thread from the same or an earlier attempt. If the timestamp is missing, invalid, or unavailable, the alert falls back to a new channel message, so it does not depend on the approval notification succeeding. The completion workflow must be present on the default branch to run. It only acts on runs that a push or a manual dispatch started in this repository.

## Dependency order

Packages are released sequentially in the following order to respect transitive dependencies:

1. **posthog** (core) — must be released first
2. **posthog-android** — depends on posthog core
3. **posthog-server** — depends on posthog core
4. **posthog-android-gradle-plugin**

If `posthog-android` or `posthog-server` have pending changes, ensure `posthog` (core) is released first (or has no pending changes). The `Release packages` job publishes packages one after another and stops at the first failure.

## Tag naming convention

Tags are created automatically by the release workflow:

- `core-v3.23.0` → posthog core module
- `android-v3.23.0` → posthog-android module
- `server-v1.0.1` → posthog-server module
- `androidPlugin-v1.0.1` → posthog-android-gradle-plugin module

## Maven Central credentials

Store the GPG key, passphrase and Sonatype token as secrets of the protected [`Release` environment](https://github.com/PostHog/posthog-android/settings/environments), not as repository secrets. Only the approved `Release packages` job can read them.

When rotating shared credentials, also update the [KMP `Release` environment](https://github.com/PostHog/posthog-kmp/settings/environments). Verify a signed publication from each repository before retiring the old credentials.

## Rotating Sonatype User Token

The release workflow uses a Sonatype user token for authentication when publishing to Maven Central.

1. **Generate a new user token**:
   - Go to [Maven Central Repository](https://central.sonatype.com/usertoken)
   - Log in with PostHog credentials
   - Generate a new user token
   - Copy the username and password values

2. **Update the `Release` environment secrets**: Set `SONATYPE_USERNAME` and `SONATYPE_PASSWORD` to the new values.

3. **Revoke the old token (previous owner)**:
   - Go to [Maven Central Repository](https://central.sonatype.com/usertoken)
   - Revoke any previous tokens used

```yaml
env:
   SONATYPE_USERNAME: ${{ secrets.SONATYPE_USERNAME }}
   SONATYPE_PASSWORD: ${{ secrets.SONATYPE_PASSWORD }}
```

These environment variables are used in [PostHogPublishConfig.kt](https://github.com/PostHog/posthog-android/blob/main/buildSrc/src/main/java/PostHogPublishConfig.kt):

```kotlin
val sonatypeUsername = System.getenv("SONATYPE_USERNAME")
val sonatypePassword = System.getenv("SONATYPE_PASSWORD")
```

## Rotating GPG

The release workflow uses a GPG key to sign artifacts when publishing to Maven Central.

1. **Generate a new GPG key**:
   - Follow [this](https://central.sonatype.org/publish/requirements/gpg/) tutorial
   - `gpg --full-generate-key`
   - Use your PostHog email
   - A strong password (save in your password manager)
   - Default key type: RSA and RSA
   - Length: 4096
   - Remove expiration
   - After creation, save the revocation certificate in your password manager
   - Upload the key to a [public server](https://central.sonatype.org/publish/requirements/gpg/#distributing-your-public-key)
   - `gpg --keyserver keys.openpgp.org --send-keys $ID`
   - Visit the keyserver URL and confirm email
   - Export the private key (ASCII armored) — `gpg --export-secret-keys --armor $ID`

2. **Update the `Release` environment secrets**: Set `GPG_PRIVATE_KEY` and `GPG_PASSPHRASE` to the new values.

3. **Revoke the old GPG key (previous owner)**:
   - Go to [GPG Keychain](https://gpgtools.org/)
   - Revoke the GPG key
   - Update the key to a public server after revoking

```yaml
env:
   GPG_PRIVATE_KEY: ${{ secrets.GPG_PRIVATE_KEY }}
   GPG_PASSPHRASE: ${{ secrets.GPG_PASSPHRASE }}
```

These environment variables are used in [PostHogPublishConfig.kt](https://github.com/PostHog/posthog-android/blob/main/buildSrc/src/main/java/PostHogPublishConfig.kt):

```kotlin
val privateKey = System.getenv("GPG_PRIVATE_KEY")
val password = System.getenv("GPG_PASSPHRASE")
```
