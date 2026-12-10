// Renders the new clones in a jscpd JSON report as a job summary plus inline PR annotations, and sets the step result.
// Usage: node duplication-report.mjs <jscpd-report.json> <jscpd-exit-status> <pr.diff>
// Needs a report from a run with --baseline-from-ref, which sets `isNew` on each clone, and the PR's
// `git diff --unified=0` against the base. A new clone fails only if it includes code the PR added; a clone that is
// new only because an edit moved the boundaries of existing duplication is listed as a note and a warning annotation
// and does not fail. Source files are read from the working directory, which must be the checked-out PR commit.
// Exits 1 when a clone fails or jscpd itself exited non-zero (e.g. --fail-on-empty).
import { readFileSync } from 'node:fs';
import { summary } from './gh.mjs';
import { addedCodeLines, cloneRange, mergeClones, partitionByAddedCode, touchedCloneWarning, escapeCommandData, escapeCommandProperty } from './lib.mjs';

// Display caps only; they don't change what fails the gate.
const MAX_CLONES = 5;
const MAX_SNIPPET_LINES = 40;

const [file, status, diffFile] = process.argv.slice(2);
if (!file || !status || !diffFile) {
  console.error('usage: duplication-report.mjs <jscpd-report.json> <jscpd-exit-status> <pr.diff>');
  process.exit(2);
}
const report = JSON.parse(readFileSync(file, 'utf8'));
/**
 * Reads a file from the checked-out PR commit, which is the new side of the diff.
 * @param {string} path repository-relative path
 * @returns {string|null} the content, or null when the file cannot be read
 */
const readSource = (path) => {
  try {
    return readFileSync(path, 'utf8');
  } catch {
    return null;
  }
};
const added = addedCodeLines(readFileSync(diffFile, 'utf8'), readSource);
const partition = partitionByAddedCode((report.duplicates ?? []).filter((d) => d.isNew), added);
const clones = mergeClones(partition.failing);
const skipped = mergeClones(partition.skipped);
const loc = (f) => {
  const [s, e] = cloneRange(f);
  return `${f.name}:${s}-${e}`;
};
const jscpdFailed = status !== '0';
const jscpdNote = `jscpd exited with status ${status}. See the step log.`;

const skippedNote = [];
if (skipped.length) {
  skippedNote.push(
    `${skipped.length} clone${skipped.length === 1 ? ' is' : 's are'} new only because this PR edited near code that was already duplicated. They include no added code, so they do not fail the check:`,
    '',
    ...skipped.map((d) => `- \`${loc(d.firstFile)}\` and \`${loc(d.secondFile)}\``),
  );
  console.log(['Not failing:', ...skipped.map((d) => `  ${loc(d.firstFile)} matches ${loc(d.secondFile)}`)].join('\n'));
  for (const d of skipped) console.log(touchedCloneWarning(d));
}

if (clones.length === 0) {
  const text = jscpdFailed ? `No new duplicated code in the report, but ${jscpdNote}` : 'No new duplicated code.';
  summary([`### Duplication delta`, '', text, ...(skippedNote.length ? ['', ...skippedNote] : [])].join('\n'));
  console.log(text);
  process.exit(jscpdFailed ? 1 : 0);
}

// Annotate every clone, not just the ones listed below. GitHub shows only the first 10 annotations per step,
// and each clone emits two (one per file), so only the first 5 clones are shown inline.
for (const d of clones) {
  for (const [a, b] of [[d.firstFile, d.secondFile], [d.secondFile, d.firstFile]]) {
    const [s, e] = cloneRange(a);
    console.log(`::error file=${escapeCommandProperty(a.name)},line=${s},endLine=${e},title=Duplicated code::${escapeCommandData(`${d.lines} lines duplicated with ${loc(b)}`)}`);
  }
}

const out = [
  `### Duplication delta: ${clones.length} new clone${clones.length === 1 ? '' : 's'}`,
  '',
  'Each block below includes code this PR adds and matches code elsewhere in the repo. Extract the shared code, or change one copy so they no longer match.',
  '',
];

for (const [i, d] of clones.slice(0, MAX_CLONES).entries()) {
  out.push(`#### ${i + 1}. ${d.lines} lines`, '', `- \`${loc(d.firstFile)}\``, `- \`${loc(d.secondFile)}\``);
  if (d.fragment) {
    const snippet = d.fragment.split('\n');
    const shown = snippet.slice(0, MAX_SNIPPET_LINES).join('\n');
    // A longer fence than any backtick run in the code keeps embedded ``` (e.g. Javadoc) from closing the block.
    const fence = '`'.repeat(Math.max(3, ...(shown.match(/`+/g) ?? []).map((m) => m.length + 1)));
    out.push('', `${fence}java`, shown, snippet.length > MAX_SNIPPET_LINES ? `// ... ${snippet.length - MAX_SNIPPET_LINES} more line(s)` : '', fence);
  }
  out.push('');
}
if (clones.length > MAX_CLONES) {
  out.push(`...and ${clones.length - MAX_CLONES} more. The full list is in the \`jscpd-report\` artifact on this run.`);
}

if (skippedNote.length) out.push('', ...skippedNote);
if (jscpdFailed) out.push('', jscpdNote);

summary(out.join('\n'));
process.exit(1);
