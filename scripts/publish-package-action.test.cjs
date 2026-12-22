'use strict';

const assert = require('node:assert/strict');
const { execFileSync, spawnSync } = require('node:child_process');
const { chmodSync, copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { describe, it } = require('node:test');

const REPO_ROOT = join(__dirname, '..');
const ACTION_PATH = join(REPO_ROOT, '.github', 'actions', 'publish-package', 'action.yaml');

function extractActionStep(actionText, stepNamePrefix) {
    const lines = actionText.replace(/\r\n/g, '\n').split('\n');
    const escapedPrefix = stepNamePrefix.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const headerPattern = new RegExp(`^(\\s*)- name:\\s*${escapedPrefix}`);
    const startIndex = lines.findIndex((line) => headerPattern.test(line));
    assert.notEqual(startIndex, -1, `Expected step starting with "${stepNamePrefix}" in action.yaml`);

    const stepIndent = headerPattern.exec(lines[startIndex])[1].length;
    const nextStepPattern = new RegExp(`^ {${stepIndent}}- `);
    let endIndex = lines.length;
    for (let i = startIndex + 1; i < lines.length; i += 1) {
        const line = lines[i];
        if (line.trim() === '') continue;
        const indent = line.match(/^ */)[0].length;
        if (indent < stepIndent || nextStepPattern.test(line)) {
            endIndex = i;
            break;
        }
    }

    const stepLines = lines.slice(startIndex, endIndex);
    const ifLine = stepLines.find((line) => /^\s+if:\s*/.test(line));
    const ifExpr = ifLine ? ifLine.replace(/^\s+if:\s*/, '').trim() : null;

    const runIndex = stepLines.findIndex((line) => /^\s+run:\s*\|\s*$/.test(line));
    assert.notEqual(runIndex, -1, `Expected multiline run block in step "${stepNamePrefix}"`);
    const runKeyIndent = stepLines[runIndex].match(/^ */)[0].length;

    const scriptLines = [];
    let bodyIndent = null;
    for (let i = runIndex + 1; i < stepLines.length; i += 1) {
        const line = stepLines[i];
        if (line.trim() === '') {
            scriptLines.push('');
            continue;
        }
        const indent = line.match(/^ */)[0].length;
        if (indent <= runKeyIndent) break;
        if (bodyIndent === null) bodyIndent = indent;
        scriptLines.push(line.slice(bodyIndent));
    }

    return {
        ifExpr,
        runScript: scriptLines.join('\n'),
    };
}

function parseKeyValueFile(filePath) {
    const result = {};
    if (!readFileSync(filePath, 'utf8').trim()) return result;
    for (const line of readFileSync(filePath, 'utf8').split(/\r?\n/)) {
        if (!line) continue;
        const eq = line.indexOf('=');
        if (eq !== -1) {
            result[line.slice(0, eq)] = line.slice(eq + 1);
        }
    }
    return result;
}

function makeGhStub(body) {
    return `#!/usr/bin/env bash
"${process.execPath}" -e 'process.stdout.write(JSON.stringify(process.argv.slice(1)) + "\\n")' -- "$@" >> "$GH_LOG_FILE"
${body}
`;
}

function readGhCalls(logPath) {
    const raw = readFileSync(logPath, 'utf8').trim();
    if (!raw) return [];
    return raw.split('\n').map((line) => JSON.parse(line));
}

function createFixture({ version = '2.32.0', createTag = false, ghStubBody }) {
    const dir = mkdtempSync(join(tmpdir(), 'publish-package-action-'));
    try {
        const binDir = join(dir, 'bin');
        const pkgDir = join(dir, 'posthog-server');
        const scriptsDir = join(dir, 'scripts');
        mkdirSync(binDir, { recursive: true });
        mkdirSync(pkgDir, { recursive: true });
        mkdirSync(scriptsDir, { recursive: true });

        copyFileSync(join(REPO_ROOT, 'scripts', 'extract-release-notes.cjs'), join(scriptsDir, 'extract-release-notes.cjs'));
        writeFileSync(join(pkgDir, 'package.json'), JSON.stringify({ name: 'posthog-server', version }, null, 2));
        writeFileSync(
            join(pkgDir, 'CHANGELOG.md'),
            [
                '## Next',
                '',
                '## 2.32.0',
                '',
                '### Minor Changes',
                '',
                '- abc1234: Add release hardening',
                '',
                '## 2.31.0',
                '',
                '### Patch Changes',
                '',
                '- def5678: Prior release',
                '',
            ].join('\n'),
        );

        const ghPath = join(binDir, 'gh');
        writeFileSync(ghPath, makeGhStub(ghStubBody));
        chmodSync(ghPath, 0o755);

        const ghLogPath = join(dir, 'gh-calls.log');
        writeFileSync(ghLogPath, '');
        const githubOutputPath = join(dir, 'github-output.txt');
        const githubEnvPath = join(dir, 'github-env.txt');
        writeFileSync(githubOutputPath, '');
        writeFileSync(githubEnvPath, '');

        const git = (...args) =>
            execFileSync('git', args, {
                cwd: dir,
                env: {
                    ...process.env,
                    GIT_CONFIG_GLOBAL: '/dev/null',
                    GIT_CONFIG_NOSYSTEM: '1',
                    GIT_AUTHOR_NAME: 'Test',
                    GIT_AUTHOR_EMAIL: 'test@example.com',
                    GIT_COMMITTER_NAME: 'Test',
                    GIT_COMMITTER_EMAIL: 'test@example.com',
                },
                stdio: 'pipe',
            });

        git('init');
        git('add', '.');
        git('commit', '--no-gpg-sign', '-m', 'init');
        git('tag', 'server-v2.31.0');
        if (createTag) {
            git('tag', 'server-v2.32.0');
        }

        return {
            dir,
            binDir,
            ghLogPath,
            githubOutputPath,
            githubEnvPath,
            git,
            cleanup: () => rmSync(dir, { recursive: true, force: true }),
        };
    } catch (err) {
        rmSync(dir, { recursive: true, force: true });
        throw err;
    }
}

describe('publish-package action detect-version and Create GitHub release steps', () => {
    const actionText = readFileSync(ACTION_PATH, 'utf8');
    const detectStep = extractActionStep(actionText, 'Detect version change for');
    const releaseStep = extractActionStep(actionText, 'Create GitHub release for');

    it('gates Create GitHub release on tag output without bypassing upstream failure checks', () => {
        assert.equal(releaseStep.ifExpr, "steps.detect-version.outputs.tag != ''");
    });

    it('skips POST and exits 0 when tag already exists and GET release returns 200', () => {
        const fixture = createFixture({
            createTag: true,
            ghStubBody: `if [[ "$*" == *"--method POST"* ]]; then
  echo "POST should not be called" >&2
  exit 99
fi
printf 'HTTP/2.0 200 OK\\r\\nContent-Type: application/json\\r\\n\\r\\n{"id":123}\\n'
exit 0`,
        });

        try {
            const baseEnv = {
                ...process.env,
                PATH: `${fixture.binDir}:${process.env.PATH}`,
                GH_LOG_FILE: fixture.ghLogPath,
                GITHUB_OUTPUT: fixture.githubOutputPath,
                GITHUB_ENV: fixture.githubEnvPath,
                GITHUB_REPOSITORY: 'PostHog/posthog-android',
                GH_TOKEN: 'test-token',
                PACKAGE_NAME: 'posthog-server',
                TAG_PREFIX: 'server',
                CHANGELOG_FILE: 'posthog-server/CHANGELOG.md',
            };

            const detectRes = spawnSync('bash', ['-c', detectStep.runScript], {
                cwd: fixture.dir,
                env: baseEnv,
                encoding: 'utf8',
            });
            assert.equal(detectRes.status, 0, detectRes.stderr);

            const outputs = parseKeyValueFile(fixture.githubOutputPath);
            assert.equal(outputs['has-new-version'], 'false');
            assert.equal(outputs.version, '2.32.0');
            assert.equal(outputs.tag, 'server-v2.32.0');

            const releaseRes = spawnSync('bash', ['-c', releaseStep.runScript], {
                cwd: fixture.dir,
                env: { ...baseEnv, RELEASE_TAG: outputs.tag },
                encoding: 'utf8',
            });
            assert.equal(releaseRes.status, 0, releaseRes.stderr);
            assert.match(releaseRes.stdout, /GitHub release server-v2\.32\.0 already exists - skipping/);

            const calls = readGhCalls(fixture.ghLogPath);
            assert.equal(calls.length, 1);
            assert.ok(calls[0].includes('/repos/PostHog/posthog-android/releases/tags/server-v2.32.0'));
        } finally {
            fixture.cleanup();
        }
    });

    it('creates GitHub release when tag already exists and GET release returns 404', () => {
        const fixture = createFixture({
            createTag: true,
            ghStubBody: `if [[ "$*" == *"--method POST"* ]]; then
  echo '{"id":456}'
  exit 0
fi
printf 'HTTP/2.0 404 Not Found\\r\\nContent-Type: application/json\\r\\n\\r\\n{"message":"Not Found"}\\n'
echo 'gh: Not Found (HTTP 404)' >&2
exit 1`,
        });

        try {
            const baseEnv = {
                ...process.env,
                PATH: `${fixture.binDir}:${process.env.PATH}`,
                GH_LOG_FILE: fixture.ghLogPath,
                GITHUB_OUTPUT: fixture.githubOutputPath,
                GITHUB_ENV: fixture.githubEnvPath,
                GITHUB_REPOSITORY: 'PostHog/posthog-android',
                GH_TOKEN: 'test-token',
                PACKAGE_NAME: 'posthog-server',
                TAG_PREFIX: 'server',
                CHANGELOG_FILE: 'posthog-server/CHANGELOG.md',
            };

            const detectRes = spawnSync('bash', ['-c', detectStep.runScript], {
                cwd: fixture.dir,
                env: baseEnv,
                encoding: 'utf8',
            });
            assert.equal(detectRes.status, 0, detectRes.stderr);

            const outputs = parseKeyValueFile(fixture.githubOutputPath);
            assert.equal(outputs['has-new-version'], 'false');
            assert.equal(outputs.version, '2.32.0');
            assert.equal(outputs.tag, 'server-v2.32.0');

            const releaseRes = spawnSync('bash', ['-c', releaseStep.runScript], {
                cwd: fixture.dir,
                env: { ...baseEnv, RELEASE_TAG: outputs.tag },
                encoding: 'utf8',
            });
            assert.equal(releaseRes.status, 0, releaseRes.stderr);

            const calls = readGhCalls(fixture.ghLogPath);
            assert.equal(calls.length, 2);
            assert.ok(calls[0].includes('/repos/PostHog/posthog-android/releases/tags/server-v2.32.0'));
            assert.ok(calls[1].includes('--method'));
            assert.ok(calls[1].includes('POST'));
            assert.ok(calls[1].includes('/repos/PostHog/posthog-android/releases'));
            assert.ok(calls[1].includes('tag_name=server-v2.32.0'));
            assert.ok(calls[1].includes('body=### Minor Changes\n\n- abc1234: Add release hardening'));
        } finally {
            fixture.cleanup();
        }
    });

    it('handles HTTP/2 status lines without a reason phrase on 404', () => {
        const fixture = createFixture({
            createTag: true,
            ghStubBody: `if [[ "$*" == *"--method POST"* ]]; then
  echo '{"id":457}'
  exit 0
fi
printf 'HTTP/2 404\\r\\nContent-Type: application/json\\r\\n\\r\\n{"message":"Not Found"}\\n'
echo 'gh: Not Found (HTTP 404)' >&2
exit 1`,
        });

        try {
            const releaseRes = spawnSync('bash', ['-c', releaseStep.runScript], {
                cwd: fixture.dir,
                env: {
                    ...process.env,
                    PATH: `${fixture.binDir}:${process.env.PATH}`,
                    GH_LOG_FILE: fixture.ghLogPath,
                    GITHUB_REPOSITORY: 'PostHog/posthog-android',
                    GH_TOKEN: 'test-token',
                    RELEASE_TAG: 'server-v2.32.0',
                    TAG_PREFIX: 'server',
                    CHANGELOG_FILE: 'posthog-server/CHANGELOG.md',
                },
                encoding: 'utf8',
            });
            assert.equal(releaseRes.status, 0, releaseRes.stderr);
            const calls = readGhCalls(fixture.ghLogPath);
            assert.equal(calls.length, 2);
            assert.ok(calls[1].includes('POST'));
        } finally {
            fixture.cleanup();
        }
    });

    it('fails closed without POST when GET release returns 502 or network error', () => {
        for (const scenario of [
            {
                label: '502 Bad Gateway',
                ghStubBody: `printf 'HTTP/2.0 502 Bad Gateway\\r\\n\\r\\n'
echo 'gh: Bad Gateway (HTTP 502)' >&2
exit 1`,
                expectedErr: /http=502/,
            },
            {
                label: 'network error',
                ghStubBody: `echo 'Post "https://api.github.com": dial tcp: lookup failed' >&2
exit 1`,
                expectedErr: /http=unknown/,
            },
        ]) {
            const fixture = createFixture({
                createTag: true,
                ghStubBody: scenario.ghStubBody,
            });

            try {
                const releaseRes = spawnSync('bash', ['-c', releaseStep.runScript], {
                    cwd: fixture.dir,
                    env: {
                        ...process.env,
                        PATH: `${fixture.binDir}:${process.env.PATH}`,
                        GH_LOG_FILE: fixture.ghLogPath,
                        GITHUB_REPOSITORY: 'PostHog/posthog-android',
                        GH_TOKEN: 'test-token',
                        RELEASE_TAG: 'server-v2.32.0',
                        TAG_PREFIX: 'server',
                        CHANGELOG_FILE: 'posthog-server/CHANGELOG.md',
                    },
                    encoding: 'utf8',
                });
                assert.equal(releaseRes.status, 1, `Expected exit 1 for ${scenario.label}`);
                assert.match(releaseRes.stderr, scenario.expectedErr);

                const calls = readGhCalls(fixture.ghLogPath);
                assert.equal(calls.length, 1, `Should not call POST on ${scenario.label}`);
                assert.ok(!calls[0].includes('POST'));
            } finally {
                fixture.cleanup();
            }
        }
    });

    it('creates GitHub release on fresh release when tag does not exist yet (has-new-version=true)', () => {
        const fixture = createFixture({
            createTag: false,
            ghStubBody: `if [[ "$*" == *"--method POST"* ]]; then
  echo '{"id":789}'
  exit 0
fi
printf 'HTTP/2.0 404 Not Found\\r\\nContent-Type: application/json\\r\\n\\r\\n{"message":"Not Found"}\\n'
echo 'gh: Not Found (HTTP 404)' >&2
exit 1`,
        });

        try {
            const baseEnv = {
                ...process.env,
                PATH: `${fixture.binDir}:${process.env.PATH}`,
                GH_LOG_FILE: fixture.ghLogPath,
                GITHUB_OUTPUT: fixture.githubOutputPath,
                GITHUB_ENV: fixture.githubEnvPath,
                GITHUB_REPOSITORY: 'PostHog/posthog-android',
                GH_TOKEN: 'test-token',
                PACKAGE_NAME: 'posthog-server',
                TAG_PREFIX: 'server',
                CHANGELOG_FILE: 'posthog-server/CHANGELOG.md',
            };

            const detectRes = spawnSync('bash', ['-c', detectStep.runScript], {
                cwd: fixture.dir,
                env: baseEnv,
                encoding: 'utf8',
            });
            assert.equal(detectRes.status, 0, detectRes.stderr);

            const outputs = parseKeyValueFile(fixture.githubOutputPath);
            assert.equal(outputs['has-new-version'], 'true');
            assert.equal(outputs.version, '2.32.0');
            assert.equal(outputs.tag, 'server-v2.32.0');

            // Simulate the Tag and push step running before Create GitHub release.
            fixture.git('tag', outputs.tag);

            const releaseRes = spawnSync('bash', ['-c', releaseStep.runScript], {
                cwd: fixture.dir,
                env: { ...baseEnv, RELEASE_TAG: outputs.tag },
                encoding: 'utf8',
            });
            assert.equal(releaseRes.status, 0, releaseRes.stderr);

            const calls = readGhCalls(fixture.ghLogPath);
            assert.equal(calls.length, 2);
            assert.ok(calls[1].includes('POST'));
            assert.ok(calls[1].includes('tag_name=server-v2.32.0'));
            assert.ok(calls[1].includes('body=### Minor Changes\n\n- abc1234: Add release hardening'));
        } finally {
            fixture.cleanup();
        }
    });

    it('omits tag output when package.json version is empty so Create GitHub release is skipped', () => {
        const fixture = createFixture({
            version: '',
            createTag: false,
            ghStubBody: 'exit 99',
        });

        try {
            const detectRes = spawnSync('bash', ['-c', detectStep.runScript], {
                cwd: fixture.dir,
                env: {
                    ...process.env,
                    GITHUB_OUTPUT: fixture.githubOutputPath,
                    GITHUB_ENV: fixture.githubEnvPath,
                    PACKAGE_NAME: 'posthog-server',
                    TAG_PREFIX: 'server',
                },
                encoding: 'utf8',
            });
            assert.equal(detectRes.status, 0, detectRes.stderr);

            const outputs = parseKeyValueFile(fixture.githubOutputPath);
            assert.equal(outputs['has-new-version'], 'false');
            assert.equal(outputs.tag, undefined);
            assert.equal(outputs.version, undefined);
        } finally {
            fixture.cleanup();
        }
    });
});
