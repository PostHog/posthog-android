'use strict';

const assert = require('node:assert/strict');
const { existsSync, readFileSync } = require('node:fs');
const { join } = require('node:path');
const { describe, it } = require('node:test');

const REPO_ROOT = join(__dirname, '..');

function extractStepBlock(workflowText, stepName) {
    const lines = workflowText.replace(/\r\n/g, '\n').split('\n');
    const escapedName = stepName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const headerPattern = new RegExp(`^(\\s*)- name:\\s*['"]?${escapedName}['"]?\\s*$`);
    const startIndex = lines.findIndex((line) => headerPattern.test(line));
    assert.notEqual(startIndex, -1, `Expected step "${stepName}" in workflow`);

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
    return lines.slice(startIndex, endIndex).join('\n');
}

function parsePublishSteps(workflowText) {
    const lines = workflowText.replace(/\r\n/g, '\n').split('\n');
    const publishSteps = [];

    for (let i = 0; i < lines.length; i += 1) {
        if (!/^\s*uses:\s*\.\/\.github\/actions\/publish-package\s*$/.test(lines[i])) {
            continue;
        }
        const propsIndent = lines[i].match(/^ */)[0].length;
        const inputs = {};
        let inWith = false;
        let withIndent = -1;

        for (let j = i + 1; j < lines.length; j += 1) {
            const line = lines[j];
            if (line.trim() === '' || line.trim().startsWith('#')) continue;
            const indent = line.match(/^ */)[0].length;
            if (indent < propsIndent || (indent === propsIndent && /^\s*-\s/.test(line))) {
                break;
            }
            if (!inWith) {
                if (/^\s*with:\s*$/.test(line)) {
                    inWith = true;
                } else if (indent <= propsIndent) {
                    break;
                }
                continue;
            }
            if (withIndent === -1) {
                withIndent = indent;
            }
            if (indent < withIndent) {
                break;
            }
            const kv = line.trim().match(/^([a-z-]+):\s*(.+?)\s*$/);
            if (kv) {
                inputs[kv[1]] = kv[2].replace(/^['"]|['"]$/g, '');
            }
        }
        publishSteps.push(inputs);
    }
    return publishSteps;
}

function parseMakefileTargets(makefileText) {
    const lines = makefileText.replace(/\r\n/g, '\n').split('\n');
    const targets = new Map();
    let currentTarget = null;

    for (const line of lines) {
        const targetMatch = /^([A-Za-z0-9_.-]+):(?:\s|$)/.exec(line);
        if (targetMatch && targetMatch[1] !== '.PHONY') {
            currentTarget = targetMatch[1];
            targets.set(currentTarget, []);
            continue;
        }
        if (currentTarget && line.startsWith('\t')) {
            targets.get(currentTarget).push(line.slice(1).trim());
        } else if (line.trim() !== '' && !line.startsWith('#')) {
            currentTarget = null;
        }
    }
    return targets;
}

function parsePnpmWorkspacePackages(workspaceText) {
    const lines = workspaceText.replace(/\r\n/g, '\n').split('\n');
    const packages = [];
    let inPackages = false;

    for (const line of lines) {
        if (/^packages:\s*$/.test(line)) {
            inPackages = true;
            continue;
        }
        if (!inPackages) continue;
        if (line.trim() === '' || line.trim().startsWith('#')) continue;
        if (!/^\s+-\s+/.test(line)) break;
        const item = line.replace(/^\s+-\s+/, '').trim().replace(/^['"]|['"]$/g, '');
        packages.push(item);
    }
    return packages;
}

describe('release-packages.json manifest and workflow parity', () => {
    const manifestPath = join(REPO_ROOT, 'scripts', 'release-packages.json');
    const releaseWorkflowPath = join(REPO_ROOT, '.github', 'workflows', 'release.yml');
    const makefilePath = join(REPO_ROOT, 'Makefile');
    const pnpmWorkspacePath = join(REPO_ROOT, 'pnpm-workspace.yaml');

    const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'));
    const releaseWorkflow = readFileSync(releaseWorkflowPath, 'utf8');
    const makefile = readFileSync(makefilePath, 'utf8');
    const pnpmWorkspace = readFileSync(pnpmWorkspacePath, 'utf8');

    it('has valid, unique entries and existing package.json files', () => {
        assert.ok(Array.isArray(manifest) && manifest.length > 0, 'manifest must be a non-empty array');

        const names = new Set();
        const tagPrefixes = new Set();
        const dryTasks = new Set();

        for (const entry of manifest) {
            assert.equal(typeof entry, 'object');
            assert.match(entry.name, /^[a-z0-9-]+$/, `Invalid package name: ${entry.name}`);
            assert.match(entry.tagPrefix, /^[A-Za-z0-9._-]+$/, `Invalid tagPrefix: ${entry.tagPrefix}`);
            assert.match(
                entry.dryReleaseTask,
                /^:[a-z0-9-]+:publishToMavenLocal$/,
                `Invalid dryReleaseTask: ${entry.dryReleaseTask}`,
            );

            assert.ok(!names.has(entry.name), `Duplicate package name: ${entry.name}`);
            assert.ok(!tagPrefixes.has(entry.tagPrefix), `Duplicate tagPrefix: ${entry.tagPrefix}`);
            assert.ok(!dryTasks.has(entry.dryReleaseTask), `Duplicate dryReleaseTask: ${entry.dryReleaseTask}`);
            names.add(entry.name);
            tagPrefixes.add(entry.tagPrefix);
            dryTasks.add(entry.dryReleaseTask);

            const pkgJsonPath = join(REPO_ROOT, entry.name, 'package.json');
            assert.ok(existsSync(pkgJsonPath), `Missing ${entry.name}/package.json`);
            const pkgJson = JSON.parse(readFileSync(pkgJsonPath, 'utf8'));
            assert.match(
                pkgJson.version,
                /^[0-9]+\.[0-9]+\.[0-9]+([+-][0-9A-Za-z.-]+)?$/,
                `Invalid version in ${entry.name}/package.json: ${pkgJson.version}`,
            );
        }
    });

    it('is used by both untagged-version check and dry-release steps without hardcoded PACKAGES lists', () => {
        const checkStep = extractStepBlock(releaseWorkflow, 'Ensure current package versions are tagged');
        assert.match(checkStep, /scripts\/release-packages\.json/);
        assert.doesNotMatch(checkStep, /\bPACKAGES=\(/);

        const dryReleaseStep = extractStepBlock(releaseWorkflow, 'Dry release changed packages');
        assert.match(dryReleaseStep, /scripts\/release-packages\.json/);
        assert.doesNotMatch(dryReleaseStep, /\bPACKAGES=\(/);
    });

    it('matches Publish steps in release.yml and corresponding Makefile targets in exact order', () => {
        const publishSteps = parsePublishSteps(releaseWorkflow);
        const makefileTargets = parseMakefileTargets(makefile);

        assert.equal(
            publishSteps.length,
            manifest.length,
            `Expected ${manifest.length} publish-package steps, found ${publishSteps.length}`,
        );

        manifest.forEach((pkg, index) => {
            const step = publishSteps[index];
            assert.equal(step.name, pkg.name, `Publish step #${index + 1} name mismatch`);
            assert.equal(step['tag-prefix'], pkg.tagPrefix, `Publish step #${index + 1} tag-prefix mismatch`);
            assert.equal(step.changelog, `${pkg.name}/CHANGELOG.md`, `Publish step #${index + 1} changelog mismatch`);

            const dryTarget = step['dry-target'];
            assert.ok(makefileTargets.has(dryTarget), `Missing Makefile target "${dryTarget}" for ${pkg.name}`);
            assert.deepEqual(
                makefileTargets.get(dryTarget),
                [`./gradlew ${pkg.dryReleaseTask}`],
                `Makefile target "${dryTarget}" does not match dryReleaseTask "${pkg.dryReleaseTask}"`,
            );

            const releaseTarget = step['release-target'];
            assert.ok(
                makefileTargets.has(releaseTarget),
                `Missing Makefile target "${releaseTarget}" for ${pkg.name}`,
            );
            assert.match(
                makefileTargets.get(releaseTarget)[0] || '',
                new RegExp('^\\./gradlew :' + pkg.name + ':publishToSonatype '),
                `Makefile target "${releaseTarget}" does not publish :${pkg.name}:publishToSonatype`,
            );
        });
    });

    it('matches Sync versions to gradle.properties and pnpm-workspace.yaml', () => {
        const manifestNames = manifest.map((pkg) => pkg.name);

        const syncStep = extractStepBlock(releaseWorkflow, 'Sync versions to gradle.properties');
        const syncedPackages = [...syncStep.matchAll(/require\('\.\/([^'/]+)\/package\.json'\)\.version/g)].map(
            (match) => match[1],
        );
        assert.deepEqual(syncedPackages, manifestNames);

        const workspacePackages = parsePnpmWorkspacePackages(pnpmWorkspace);
        assert.deepEqual(workspacePackages, manifestNames);
    });
});
