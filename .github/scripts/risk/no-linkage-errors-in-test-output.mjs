/**
 * Fails the build when a test JVM logged a linkage error, or a service module ran its tests without an SLF4J provider.
 *
 * A dependency bump can leave two libraries on one classpath that no longer fit. When the resulting error is thrown in
 * a background thread the tests still pass, so this reads the Maven log and the surefire reports instead of the test
 * results. Expected lines and modules are listed with a reason under `testOutput` in `.github/risk/policy.json`.
 *
 * Usage: node no-linkage-errors-in-test-output.mjs <maven-log> [surefire-report.xml...]
 */
import { readFileSync } from 'node:fs';
import { summary } from './gh.mjs';
import { findLinkageErrors, modulesMissingSlf4jProvider, escapeCommandData } from './lib.mjs';

const [log, ...reportPaths] = process.argv.slice(2);
if (!log) {
  console.error('usage: no-linkage-errors-in-test-output.mjs <maven-log> [surefire-report.xml...]');
  process.exit(2);
}
const policy = JSON.parse(readFileSync(new URL('../../risk/policy.json', import.meta.url), 'utf8'));
const cfg = policy.testOutput;

const linkage = findLinkageErrors(readFileSync(log, 'utf8'), cfg.allowedLinkageLines);
const reports = reportPaths.map((path) => ({ path, text: readFileSync(path, 'utf8') }));
const noProvider = modulesMissingSlf4jProvider(reports, cfg.slf4jNoProviderModules);

const out = [];
if (linkage.length) {
  out.push(`### ${linkage.length} linkage error(s) in the test output`, '');
  for (const l of linkage) {
    out.push(`- line ${l.line}: \`${l.text}\``);
    console.log(`::error title=Linkage error::${escapeCommandData(`Build log line ${l.line}: ${l.text}`)}`);
  }
}
if (noProvider.length) {
  out.push('', `### ${noProvider.length} module(s) ran tests without an SLF4J provider`, '');
  for (const m of noProvider) {
    out.push(`- \`${m.module || '(root)'}\`, see \`${m.report}\``);
    console.log(`::error title=No SLF4J provider::${escapeCommandData(`${m.module || '(root)'} ran its tests without an SLF4J provider, so its log output was dropped.`)}`);
  }
}
if (out.length === 0) out.push('No linkage errors in the test output.');
summary(out.join('\n'));
console.log(out.join('\n'));
process.exit(linkage.length || noProvider.length ? 1 : 0);
