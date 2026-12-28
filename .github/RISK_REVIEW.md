# Risk labels for PRs

Every PR from a branch in this repo is classified from its diff, on every push:

- **`risk:low`**: a small change that tripped none of the rules below.
- **`risk:needs-review`**: at least one rule tripped, so look closely.

The label is a **hint to reviewers**. It does not approve, block or merge anything, and it does not waive review: that is up to the branch ruleset. The findings behind a label are in the summary of the PR's **Risk classifier** run. Nothing is commented on the PR.

## Files

| File | Purpose |
| --- | --- |
| `workflows/risk-classifier.yml` | Job **Risk classifier**: sets the label |
| `workflows/quality-gates.yml` | Job **Duplication delta**, for every PR |
| `workflows/github-actions-test.yml` | **Full reactor** also produces JaCoCo reports and uploads them with the surefire XML; **Diff coverage** and **Surefire report** read that artifact, so the suite runs once |
| `risk/policy.json` | All tunable rules: categories, limits, red-flag patterns, trusted bots |
| `scripts/risk/*.mjs` | Dependency-free Node scripts; `risk.test.mjs` holds the unit tests (`node --test .github/scripts/risk/risk.test.mjs`) |
| `scripts/risk/package.json` | Pins jscpd for **Duplication delta**. The scripts themselves need no install. |
| `CODEOWNERS` | Sensitive paths that need a named owner (replace the placeholder teams) |
| `dependabot.yml` | Weekly Maven, GitHub Actions and jscpd update PRs |

### Why it runs on `pull_request`

GitHub blocks `pull_request_target` on public repos by default, so the classifier uses plain `pull_request`. That has three consequences:

- **It runs the PR's own copy** of the workflow, scripts and policy, so a PR can change its own label. The change is visible in the diff, and any change under `.github/` is itself `risk:needs-review`. This is fine for a hint, but **do not make merging depend on the label or on this job's result**. A merge gate has to run trusted code from the default branch, for example through `workflow_run`.
- **Fork PRs are not labelled**, because GitHub gives them a read-only token. Treat them as `risk:needs-review`.
- **PRs with merge conflicts are not classified** until the conflict is resolved, because GitHub does not start `pull_request` workflows for them.

The root `pom.xml` declares `jacoco-maven-plugin` (version `jacoco.version`) in `pluginManagement` for **Diff coverage**, so Dependabot updates it too.

In `github-actions-test.yml`, jobs that run PR code hold a read-only token. The surefire report is published from a separate job that only reads the uploaded XML. Keep it that way when adding jobs.

## How a PR is judged

A PR is `risk:needs-review` if **any** of the following is true. If none is, it is `risk:low`. All limits and patterns are in `risk/policy.json`.

### Needs review (any one of these)

1. **A changed file is not docs, tests or production Java.** That means anything under `.github/`, build and dependency files (`pom.xml`, Dockerfiles, scripts), migrations and SQL, API-contract models and OpenAPI files, resources and config, or any other path.
2. **Production Java is too large.** More than `lowRiskMaxLines` changed lines across the files in `src/main/java`.
3. **The PR is too large overall.** More than `limits.maxChangedLines` changed lines (450 now) or `limits.maxFiles` files (10 now), counting every file.
4. **The PR is a draft.**
5. **A path looks sensitive.** Auth, crypto or consent in the name.
6. **Security red flags in added lines.** New endpoints, authz changes, crypto, raw SQL, outbound calls, hardcoded secrets, PHI/PII identifiers, lint suppressions.
7. **Test hygiene problems.** Deleted, skipped or focused tests, new tests without assertions, or a net loss of assertions.

The one exception to rule 1 is a Dependabot **patch** bump that only changes version numbers in `pom.xml` (`<version>` lines only, no new artifacts).

### Low risk (everything else)

A `risk:low` PR changes only **docs, tests and small production Java**, stays within both size limits, and trips none of the flags above.

### How lines are counted

"Changed lines" is additions plus deletions, per file, summed. The two limits count different sets of files:

- `limits.maxChangedLines` counts **every file** in the PR (except paths in `limits.ignoreForSize`, empty by default).
- `lowRiskMaxLines` counts **only files in that category**.

Example: 40 lines of production Java, 80 of tests and 20 of docs is 140 lines in total, under 450. The Java is judged on its own 40 lines against `lowRiskMaxLines`.

Keep `lowRiskMaxLines` below `maxChangedLines`. If it is higher, the overall limit always trips first and `lowRiskMaxLines` has no effect.

The classifier runs when a PR is opened, pushed to, reopened, edited (which includes changing its base branch), or moved in or out of draft. It recomputes from scratch and
**replaces** the label, so a PR that starts as docs-only and later touches auth code flips to `risk:needs-review`.

A reviewer can correct a label by hand. The correction stays until one of those events runs the classifier again.

## Tuning

Compare the labels with what reviewers actually found, and adjust `risk/policy.json`. Red-flag patterns and the path words (`token`, `session`, `role`) are deliberately broad, so expect some false positives.

## Repository settings

1. **Branch ruleset** for the default branch: require at least 1 approval and review from Code Owners. The label does not enforce review, so without these a `risk:needs-review` PR can merge unreviewed.
   Do not make `Risk classifier` a required check: it is skipped on fork PRs and does not run on PRs with merge conflicts.
2. **Code security**: enable secret scanning with push protection and the dependency graph. CodeQL is optional and off by default (see below).

## Verify on the first real PRs

1. **Dependabot PRs.** Dependabot runs get a read-only token by default; the job's `permissions` block should raise it. Confirm the first Dependabot PR gets its label.
2. **JaCoCo argLine.** `Diff coverage` attaches JaCoCo (version from `jacoco.version` in the root pom) from the command line. A module whose surefire config sets its own `<argLine>` must write it as `<argLine>@{argLine} ...</argLine>`, with an empty `<argLine></argLine>` property as the default (see `services/picsure-dictionary/pom.xml`). Otherwise the agent is dropped and that module's files show up as "No coverage data". When the JDK moves past 25, bump JaCoCo to a release that supports it.
3. **Coverage path mapping.** Each JaCoCo report is keyed by its module's `src/main/java` root (derived from the report path), so same-named classes in different modules stay apart. Confirm on a PR that touches `src/main/java` that the summary shows a sensible percentage rather than "No coverage data". Consider setting `coverage.failOnMissingFile` to `true` once mapping is confirmed.
4. **Artifact layout.** `Diff coverage` derives module paths from where each `jacoco.xml` sits in the `test-reports` artifact (the root `pom.xml` is uploaded to anchor it at the repo root). Confirm the summary names real module paths.
5. **Duplication baseline.** `Duplication delta` fails only on clones that `origin/<base>` does not have (`--baseline-from-ref`) and that include code the PR adds. A clone that is new only because an edit moved the edges of existing duplication is listed in the job summary and marked with a warning annotation, without failing. Confirm the first runs pass on PRs that add no Java, and tune `--min-lines`/`--min-tokens` in `quality-gates.yml` if it is too strict.

## Not included, and why

- **A merge gate or auto-merge.** The label is only a hint. See "Why it runs on `pull_request`" for what a gate would need.
- **Mutation testing (PIT / Stryker)** needs plugin configuration inside the project, so it cannot be added from workflow files alone. It is the best next gate for catching tests that pass but prove nothing.
- **Dependency-review and gitleaks/trufflehog actions**: left out to avoid pinning more third-party actions. GitHub-native secret scanning covers secrets without them.
- **CodeQL / SAST**: off by default. It is free on public repos but needs a paid GitHub Code Security license on private ones. See below to turn it on.
- **Complexity thresholds and static analysis (SpotBugs, Checkstyle, PMD)**: adding them as gates would fail on existing findings. Add them with a baseline first.

## Enabling CodeQL (optional)

CodeQL adds whole-codebase security analysis (SQL injection, path traversal, deserialization, SSRF, and so on). It is free on public repos; private repos need GitHub Code Security.

1. In Settings → Code security → Code scanning, choose **CodeQL analysis → Set up → Default**, languages `java-kotlin` (add `javascript-typescript` if wanted), query suite *Default* or *Extended*.
   Default setup and an advanced `codeql.yml` workflow conflict, so use one or the other.
2. Open a PR and confirm the check is named exactly `Analyze (java-kotlin)`.
3. Observe for a couple of weeks. If it is noisy, fix or dismiss existing alerts first so it only flags new ones.
4. Add `Analyze (java-kotlin)` to the branch ruleset's required status checks. **Do this only after step 2**: requiring a check that never reports blocks every PR.

To turn it off, remove `Analyze (java-kotlin)` from the required checks first, then disable code scanning.

## Possible improvements

Not built. Ordered roughly by value.

- **Mutation testing (PIT / Stryker)** as a gate for tests that pass but prove nothing (see "Not included").
- **Baselined static analysis** (SpotBugs, PMD, Checkstyle) and CodeQL (see "Enabling CodeQL").
