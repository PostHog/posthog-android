#!/usr/bin/env node
'use strict';

const { execFileSync } = require('node:child_process');
const { readFileSync } = require('node:fs');

const DEFAULT_NOTES = 'see CHANGELOG.md';
const TAG_PREFIX_PATTERN = /^[A-Za-z0-9._-]+$/;
const VERSION_PATTERN = /^\d+(?:\.\d+)*(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$/;
const VERSION_HEADING_PATTERN = /^#{1,2}\s+(\d+(?:\.\d+)*(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?)(?:\s+.*)?$/;
const TOP_HEADING_PATTERN = /^#{1,2}\s+/;
const FENCE_PATTERN = /^\s*(`{3,}|~{3,})/;

function parseSections(changelog) {
    const lines = changelog.replace(/\r\n/g, '\n').split('\n');
    const sections = [];
    let current = null;
    let fenceChar = null;
    let fenceLen = 0;

    for (const line of lines) {
        const fenceMatch = FENCE_PATTERN.exec(line);
        if (fenceMatch) {
            const marker = fenceMatch[1];
            if (!fenceChar) {
                fenceChar = marker[0];
                fenceLen = marker.length;
            } else if (marker[0] === fenceChar && marker.length >= fenceLen && line.trim() === marker) {
                fenceChar = null;
                fenceLen = 0;
            }
            if (current) {
                current.lines.push(line);
            }
            continue;
        }

        if (!fenceChar) {
            const versionMatch = VERSION_HEADING_PATTERN.exec(line);
            if (versionMatch) {
                if (current) {
                    sections.push({
                        version: current.version,
                        body: current.lines.join('\n').trim(),
                    });
                }
                current = { version: versionMatch[1], lines: [] };
                continue;
            }

            if (current && TOP_HEADING_PATTERN.test(line)) {
                sections.push({
                    version: current.version,
                    body: current.lines.join('\n').trim(),
                });
                current = null;
                break;
            }
        }

        if (current) {
            current.lines.push(line);
        }
    }

    if (current) {
        sections.push({
            version: current.version,
            body: current.lines.join('\n').trim(),
        });
    }

    return sections;
}

function extractReleaseNotes({ changelog, tagPrefix, releaseTag, existingTags }) {
    if (!TAG_PREFIX_PATTERN.test(tagPrefix)) {
        throw new Error(`Invalid tag prefix: ${tagPrefix}`);
    }
    const expectedPrefix = `${tagPrefix}-v`;
    if (!releaseTag.startsWith(expectedPrefix)) {
        throw new Error(`Release tag "${releaseTag}" does not match prefix "${expectedPrefix}"`);
    }
    const releaseVersion = releaseTag.slice(expectedPrefix.length);
    if (!VERSION_PATTERN.test(releaseVersion)) {
        throw new Error(`Invalid version in release tag: ${releaseTag}`);
    }

    const sections = parseSections(changelog);
    if (sections.length === 0) {
        return DEFAULT_NOTES;
    }

    const priorTags = new Set(existingTags);
    priorTags.delete(releaseTag);

    const collected = [];
    const exactIndex = sections.findIndex((section) => section.version === releaseVersion);

    if (exactIndex !== -1) {
        collected.push(sections[exactIndex]);
        for (let i = exactIndex + 1; i < sections.length; i += 1) {
            const section = sections[i];
            if (section.version === releaseVersion) {
                break;
            }
            const tag = `${tagPrefix}-v${section.version}`;
            if (priorTags.has(tag)) {
                break;
            }
            collected.push(section);
        }
    } else {
        for (const section of sections) {
            const tag = `${tagPrefix}-v${section.version}`;
            if (priorTags.has(tag)) {
                break;
            }
            collected.push(section);
        }
    }

    const nonEmpty = collected.filter((section) => section.body.length > 0);
    if (nonEmpty.length === 0) {
        return DEFAULT_NOTES;
    }
    if (nonEmpty.length === 1) {
        return nonEmpty[0].body;
    }
    return nonEmpty.map((section) => `## ${section.version}\n\n${section.body}`).join('\n\n');
}

function listExistingTags(tagPrefix) {
    if (!TAG_PREFIX_PATTERN.test(tagPrefix)) {
        throw new Error(`Invalid tag prefix: ${tagPrefix}`);
    }
    const stdout = execFileSync('git', ['tag', '-l', `${tagPrefix}-v*`], {
        encoding: 'utf8',
    });
    return new Set(
        stdout
            .split(/\r?\n/)
            .map((line) => line.trim())
            .filter(Boolean),
    );
}

function parseArgs(argv) {
    const args = {};
    for (let i = 0; i < argv.length; i += 1) {
        const flag = argv[i];
        const value = argv[i + 1];
        if ((flag === '--changelog' || flag === '--tag-prefix' || flag === '--release-tag') && value !== undefined) {
            args[flag.slice(2)] = value;
            i += 1;
        } else {
            throw new Error(`Unknown or incomplete argument: ${flag}`);
        }
    }
    if (!args.changelog || !args['tag-prefix'] || !args['release-tag']) {
        throw new Error('Usage: extract-release-notes.cjs --changelog <path> --tag-prefix <prefix> --release-tag <tag>');
    }
    return args;
}

if (require.main === module) {
    const args = parseArgs(process.argv.slice(2));
    let changelog;
    try {
        changelog = readFileSync(args.changelog, 'utf8');
    } catch (error) {
        if (error.code === 'ENOENT') {
            process.stdout.write(`${DEFAULT_NOTES}\n`);
            process.exit(0);
        }
        throw error;
    }
    const existingTags = listExistingTags(args['tag-prefix']);
    const notes = extractReleaseNotes({
        changelog,
        tagPrefix: args['tag-prefix'],
        releaseTag: args['release-tag'],
        existingTags,
    });
    process.stdout.write(`${notes}\n`);
}

module.exports = {
    DEFAULT_NOTES,
    extractReleaseNotes,
    listExistingTags,
    parseSections,
};
