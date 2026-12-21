#!/usr/bin/env node
'use strict';

const { execFileSync } = require('node:child_process');
const { readFileSync } = require('node:fs');
const { parseArgs } = require('node:util');

const DEFAULT_NOTES = 'see CHANGELOG.md';
const TAG_PREFIX_PATTERN = /^[A-Za-z0-9._-]+$/;
const VERSION_SOURCE = '\\d+\\.\\d+(?:\\.\\d+)*(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?';
const VERSION_PATTERN = new RegExp(`^${VERSION_SOURCE}$`);
const VERSION_HEADING_PATTERN = new RegExp(`^#{1,2}\\s+(${VERSION_SOURCE})(?:\\s+.*)?$`);
const TOP_HEADING_PATTERN = /^#{1,2}\s+/;
const OPEN_FENCE_PATTERN = /^(`{3,}|~{3,})/;
const CLOSE_FENCE_PATTERN = /^ {0,3}(`{3,}|~{3,})\s*$/;

function parseSections(changelog) {
    const lines = changelog.replace(/\r\n/g, '\n').split('\n');
    const sections = [];
    let current = null;
    let fence = null;

    const flush = () => {
        if (!current) return;
        sections.push({ version: current.version, body: current.lines.join('\n').trim() });
        current = null;
    };

    for (const line of lines) {
        if (fence) {
            const closeMatch = CLOSE_FENCE_PATTERN.exec(line);
            if (closeMatch && closeMatch[1][0] === fence[0] && closeMatch[1].length >= fence.length) {
                fence = null;
            }
        } else {
            const openMatch = OPEN_FENCE_PATTERN.exec(line);
            if (openMatch) {
                const marker = openMatch[1];
                if (marker[0] !== '`' || !line.slice(openMatch[0].length).includes('`')) {
                    fence = marker;
                }
            } else {
                const versionMatch = VERSION_HEADING_PATTERN.exec(line);
                if (versionMatch) {
                    flush();
                    current = { version: versionMatch[1], lines: [] };
                    continue;
                }
                if (current && TOP_HEADING_PATTERN.test(line)) {
                    break;
                }
            }
        }

        if (current) {
            current.lines.push(line);
        }
    }

    flush();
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

    const stopTags = new Set(existingTags);
    stopTags.add(releaseTag);

    const exactIndex = sections.findIndex((section) => section.version === releaseVersion);
    const startIndex = exactIndex === -1 ? 0 : exactIndex;
    const collected = [];

    for (let i = startIndex; i < sections.length; i += 1) {
        const section = sections[i];
        if (i !== exactIndex && stopTags.has(`${expectedPrefix}${section.version}`)) {
            break;
        }
        collected.push(section);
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

function parseCliArgs(argv) {
    const { values } = parseArgs({
        args: argv,
        options: {
            changelog: { type: 'string' },
            'tag-prefix': { type: 'string' },
            'release-tag': { type: 'string' },
        },
        strict: true,
        allowPositionals: false,
    });
    if (!values.changelog || !values['tag-prefix'] || !values['release-tag']) {
        throw new Error('Usage: extract-release-notes.cjs --changelog <path> --tag-prefix <prefix> --release-tag <tag>');
    }
    return values;
}

if (require.main === module) {
    const args = parseCliArgs(process.argv.slice(2));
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
};
