'use strict';

const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { describe, it } = require('node:test');

const { DEFAULT_NOTES, extractReleaseNotes, listExistingTags } = require('./extract-release-notes.cjs');

const REPO_ROOT = join(__dirname, '..');

describe('extractReleaseNotes', () => {
    it('extracts a single version without repeating the version heading on a normal release', () => {
        const changelog = [
            '## Next',
            '',
            '## 2.32.0',
            '',
            '### Minor Changes',
            '',
            '- abc1234: Add feature X',
            '',
            '## 2.31.0',
            '',
            '### Patch Changes',
            '',
            '- def5678: Fix bug Y',
        ].join('\n');

        const result = extractReleaseNotes({
            changelog,
            tagPrefix: 'server',
            releaseTag: 'server-v2.32.0',
            existingTags: new Set(['server-v2.32.0', 'server-v2.31.0']),
        });

        assert.equal(result, '### Minor Changes\n\n- abc1234: Add feature X');
    });

    it('folds an untagged intermediate version into the release notes and stops at the last tagged version', () => {
        const changelog = readFileSync(join(REPO_ROOT, 'posthog-server', 'CHANGELOG.md'), 'utf8');
        const existingTags = listExistingTags('server');

        // Confirm the real repo state that motivated this fix: 2.31.1 was never tagged while 2.31.0 was.
        assert.equal(existingTags.has('server-v2.31.1'), false);
        assert.equal(existingTags.has('server-v2.31.0'), true);

        const result = extractReleaseNotes({
            changelog,
            tagPrefix: 'server',
            releaseTag: 'server-v2.32.0',
            existingTags: new Set([...existingTags, 'server-v2.32.0']),
        });

        assert.match(result, /^## 2\.32\.0\n\n### Minor Changes\n\n- 5bec350:/);
        assert.match(result, /\n\n## 2\.31\.1\n\n### Patch Changes\n\n- 5276f00:/);
        assert.doesNotMatch(result, /## 2\.31\.0/);
        assert.doesNotMatch(result, /6a93bdc/);
    });

    it('collects multiple consecutive untagged versions before stopping at the last published tag', () => {
        const changelog = [
            '## Next',
            '',
            '## 2.32.0',
            '',
            '- change C',
            '',
            '## 2.31.2',
            '',
            '- change B',
            '',
            '## 2.31.1',
            '',
            '- change A',
            '',
            '## 2.31.0',
            '',
            '- already released',
        ].join('\n');

        const result = extractReleaseNotes({
            changelog,
            tagPrefix: 'server',
            releaseTag: 'server-v2.32.0',
            existingTags: new Set(['server-v2.32.0', 'server-v2.31.0']),
        });

        assert.equal(
            result,
            ['## 2.32.0\n\n- change C', '## 2.31.2\n\n- change B', '## 2.31.1\n\n- change A'].join('\n\n'),
        );
    });

    it('handles a brand-new package with zero prior tags', () => {
        const changelog = [
            '# posthog-new-pkg',
            '',
            '## 0.1.0',
            '',
            '### Minor Changes',
            '',
            '- 1111111: Initial release',
        ].join('\n');

        const result = extractReleaseNotes({
            changelog,
            tagPrefix: 'newPkg',
            releaseTag: 'newPkg-v0.1.0',
            existingTags: new Set(['newPkg-v0.1.0']),
        });

        assert.equal(result, '### Minor Changes\n\n- 1111111: Initial release');
    });

    it('folds an untagged initial version on a brand-new package with zero prior tags', () => {
        const changelog = [
            '# posthog-new-pkg',
            '',
            '## 0.1.1',
            '',
            '- second try',
            '',
            '## 0.1.0',
            '',
            '- initial attempt',
        ].join('\n');

        const result = extractReleaseNotes({
            changelog,
            tagPrefix: 'newPkg',
            releaseTag: 'newPkg-v0.1.1',
            existingTags: new Set(['newPkg-v0.1.1']),
        });

        assert.equal(result, '## 0.1.1\n\n- second try\n\n## 0.1.0\n\n- initial attempt');
    });

    it('supports legacy dated headings (# x.y.z - YYYY-MM-DD and ## x.y.z - YYYY-MM-DD)', () => {
        const changelog = [
            '## Next',
            '',
            '# 3.32.1 - 2026-02-19',
            '',
            '- hotfix',
            '',
            '## 3.32.0 - 2026-02-16',
            '',
            '- untagged minor',
            '',
            '## 3.31.0 - 2026-02-05',
            '',
            '- published release',
        ].join('\n');

        const result = extractReleaseNotes({
            changelog,
            tagPrefix: 'android',
            releaseTag: 'android-v3.32.1',
            existingTags: new Set(['android-v3.32.1', 'android-v3.31.0', 'android-v6.5.0']),
        });

        assert.equal(result, '## 3.32.1\n\n- hotfix\n\n## 3.32.0\n\n- untagged minor');
    });

    it('ignores version-like lines inside fenced code blocks', () => {
        const changelog = [
            '## 1.2.0',
            '',
            'Example:',
            '```bash',
            '# 1.1.0 comment inside code block',
            '## 1.0.0 another comment',
            '```',
            '',
            '## 1.1.0',
            '',
            '- previous release',
        ].join('\n');

        const result = extractReleaseNotes({
            changelog,
            tagPrefix: 'core',
            releaseTag: 'core-v1.2.0',
            existingTags: new Set(['core-v1.2.0', 'core-v1.1.0']),
        });

        assert.equal(
            result,
            ['Example:', '```bash', '# 1.1.0 comment inside code block', '## 1.0.0 another comment', '```'].join('\n'),
        );
    });

    it('stops at a non-version top-level heading after collecting a version', () => {
        const changelog = [
            '## 1.0.0',
            '',
            '- release entry',
            '',
            '## Older history',
            '',
            '- legacy notes',
        ].join('\n');

        const result = extractReleaseNotes({
            changelog,
            tagPrefix: 'core',
            releaseTag: 'core-v1.0.0',
            existingTags: new Set(['core-v1.0.0']),
        });

        assert.equal(result, '- release entry');
    });

    it('falls back to default text when the changelog has no version headings or only already-tagged entries', () => {
        assert.equal(
            extractReleaseNotes({
                changelog: '## Next\n\n',
                tagPrefix: 'core',
                releaseTag: 'core-v1.0.0',
                existingTags: new Set(['core-v1.0.0']),
            }),
            DEFAULT_NOTES,
        );

        assert.equal(
            extractReleaseNotes({
                changelog: '## 1.0.0\n\n- already published\n',
                tagPrefix: 'core',
                releaseTag: 'core-v1.0.1',
                existingTags: new Set(['core-v1.0.1', 'core-v1.0.0']),
            }),
            DEFAULT_NOTES,
        );
    });

    it('handles CRLF line endings and skips empty untagged sections cleanly', () => {
        const changelog = '## Next\r\n\r\n## 2.0.0\r\n\r\n- real change\r\n\r\n## 1.9.1\r\n\r\n## 1.9.0\r\n\r\n- old\r\n';
        const result = extractReleaseNotes({
            changelog,
            tagPrefix: 'core',
            releaseTag: 'core-v2.0.0',
            existingTags: new Set(['core-v2.0.0', 'core-v1.9.0']),
        });

        assert.equal(result, '- real change');
    });

    it('stops on a duplicate current version heading and falls back to untagged entries when current version heading is missing', () => {
        const duplicateChangelog = [
            '## 2.0.0',
            '',
            '- first 2.0.0',
            '',
            '## 2.0.0',
            '',
            '- duplicate 2.0.0',
        ].join('\n');

        assert.equal(
            extractReleaseNotes({
                changelog: duplicateChangelog,
                tagPrefix: 'core',
                releaseTag: 'core-v2.0.0',
                existingTags: new Set(['core-v2.0.0']),
            }),
            '- first 2.0.0',
        );

        const missingCurrentChangelog = [
            '## 2.0.0',
            '',
            '- untagged earlier entry',
            '',
            '## 1.9.0',
            '',
            '- tagged entry',
        ].join('\n');

        assert.equal(
            extractReleaseNotes({
                changelog: missingCurrentChangelog,
                tagPrefix: 'core',
                releaseTag: 'core-v2.0.1',
                existingTags: new Set(['core-v2.0.1', 'core-v1.9.0']),
            }),
            '- untagged earlier entry',
        );
    });

    it('rejects invalid tag prefixes or mismatched release tags', () => {
        assert.throws(
            () =>
                extractReleaseNotes({
                    changelog: '## 1.0.0\n\n- x',
                    tagPrefix: 'bad prefix',
                    releaseTag: 'bad prefix-v1.0.0',
                    existingTags: new Set(),
                }),
            /Invalid tag prefix/,
        );

        assert.throws(
            () =>
                extractReleaseNotes({
                    changelog: '## 1.0.0\n\n- x',
                    tagPrefix: 'server',
                    releaseTag: 'core-v1.0.0',
                    existingTags: new Set(),
                }),
            /does not match prefix/,
        );
    });

    it('works end-to-end via CLI against real posthog-server/CHANGELOG.md and missing file fallback', () => {
        const output = execFileSync(
            process.execPath,
            [
                join(__dirname, 'extract-release-notes.cjs'),
                '--changelog',
                join(REPO_ROOT, 'posthog-server', 'CHANGELOG.md'),
                '--tag-prefix',
                'server',
                '--release-tag',
                'server-v2.32.0',
            ],
            { cwd: REPO_ROOT, encoding: 'utf8' },
        ).trim();

        assert.match(output, /^## 2\.32\.0\n\n### Minor Changes\n\n- 5bec350:/);
        assert.match(output, /\n\n## 2\.31\.1\n\n### Patch Changes\n\n- 5276f00:/);
        assert.doesNotMatch(output, /## 2\.31\.0/);

        const missingOutput = execFileSync(
            process.execPath,
            [
                join(__dirname, 'extract-release-notes.cjs'),
                '--changelog',
                join(REPO_ROOT, 'does-not-exist', 'CHANGELOG.md'),
                '--tag-prefix',
                'server',
                '--release-tag',
                'server-v2.32.0',
            ],
            { cwd: REPO_ROOT, encoding: 'utf8' },
        ).trim();

        assert.equal(missingOutput, DEFAULT_NOTES);
    });
});
