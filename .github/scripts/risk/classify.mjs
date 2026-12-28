// Labels a PR risk:low or risk:needs-review from its diff, which it reads through the API.
import { readFileSync } from 'node:fs';
import { client, summary, requireEnv } from './gh.mjs';
import { evaluate, renderReport } from './lib.mjs';

const [token, repo, prNumber] = requireEnv('GH_TOKEN', 'REPO', 'PR_NUMBER');
const policy = JSON.parse(readFileSync(new URL('../../risk/policy.json', import.meta.url), 'utf8'));
const gh = client(token, repo);

const pr = await gh.must('GET', `/repos/${repo}/pulls/${prNumber}`);
const files = await gh.paginate(`/repos/${repo}/pulls/${prNumber}/files`);
const result = evaluate({ pr, files, policy });

// Written before labelling so the findings are still there if a label call fails.
summary(renderReport({ result, sha: pr.head.sha }));

const { low, review } = policy.labels;
const [wanted, unwanted] = result.risk === 'low' ? [low, review] : [review, low];

for (const [name, color, description] of [
  [low, '0e8a16', 'Hint: small change that tripped no risk rule'],
  [review, 'd93f0b', 'Hint: review closely, see the Risk Classifier run for why'],
]) {
  await gh.request('POST', `/repos/${repo}/labels`, { name, color, description }); // 422 if it exists
}

// The label is the only output, so a failure to set it fails the run.
const labels = `/repos/${repo}/issues/${prNumber}/labels`;
await gh.must('POST', labels, { labels: [wanted] });
const removed = await gh.request('DELETE', `${labels}/${encodeURIComponent(unwanted)}`);
if (!removed.ok && removed.status !== 404) {
  throw new Error(`Could not remove label ${unwanted}: ${removed.status}`);
}

const blockers = result.findings.filter((f) => f.level === 'block').length;
console.log(`pr=${prNumber} risk=${result.risk} sha=${pr.head.sha} blockers=${blockers}`);
