"""Headless QA battery for the partitioned PIC-SURE stack. Standard library only; it prints and writes counts, never patient-level data.

  qa.py --hpds URL --store DIR [--open URL] [--api URL] [--dict URL] [--dataset NAME] [--manifest FILE ...] [--stigvars FILE] [--stigvar-limit N]
        [--require open,api,dict] [--obfuscation-threshold N] [--sample N] [--seed N] [--report-dir DIR]
        [--genomic-dir DIR [--genomic-manifest FILE | --genomic-expect FILE | --genomic-groups FILE] [--genomic-only] [--consents-as-filter]]

  --hpds      the HPDS that serves the partitions with the authorization filter on (queries carry the consents as userConsents, or as an
              authorizationFilters entry on \\_consents\\ with --consents-as-filter)
  --store     required: the partition root on this machine, one directory per partition with columnMeta.csv (the source of truth for concept
              counts). With --genomic-only it may also be one unpartitioned dataset directory (allObservationsStore.javabin with columnMeta.csv, or with only
              columnMeta.javabin: the consents values then come from the HPDS concept search)
  --open      the open-mode HPDS (filter off) over the same partitions, with or without per-partition open columnMeta files
  --api       the query-service in front of --hpds (POST /hpds/auth/query/sync, X-User-Id; the open route /hpds/open/query/sync as the website calls it)
  --dict      the dictionary service (POST /concepts with a consent filter)
  --dataset   a synthetic dataset of the local stack: its ground truth (pheno.py, as compare.py computes it) is a further source of truth
  --manifest  a loader manifest (split_manifest.json, a flow manifest.json, ingest-summary.json): partitions[] with name and patients
              and/or observations (or observationsWritten), and kind (study | global) when it has one; repeatable. A release manifest's
              source.globals must be `global`. The release has the global layout: exactly one partition of kind global, named `global` or
              `_global`, next to the study partitions (named like phsNNNNNN.cN); it is not a study partition and is left out of the per-consent
              and per-study checks (global.layout)
  --stigvars  a file of concept paths (one per line), matched exactly: no listed path may appear in the open-mode HPDS's search, and no
              listed concept of the partitions may answer a query there. A path below a listed path is not listed. Without the file the
              open stigvar check is INCONCLUSIVE
  --stigvar-limit  how many listed paths that are in the partitions' columnMeta are searched and queried (default 200; 0 = all): at least one
              per study, the rest evenly spaced in the sorted paths, so max(limit, number of studies) in all, and the calls stay bounded for
              a list of 100k+ entries. Listed paths in no examined partition are one informational row. The coverage (listed / in the
              partitions / checked) is reported as the `coverage` row and printed in the summary
  --columnmeta-root  <partition>/columnMeta.csv from another place (the flow prefix of a release's partitions/, which has none); the
              dictionary path checks are INCONCLUSIVE for a study whose partitions have no columnMeta.csv
  --require   checks a missing target must not skip (open, api, dict, stigvar): the target missing is then a setup problem (exit 2)

Checks (each one is reported per partition or per case, as PASS, FAIL, INCONCLUSIVE or SKIP):
  partition.patients      COUNT with userConsents=[partition] and no clause = the source of truth (truth, manifest; else the \\_consents\\ concept)
  partition.observations  the sum of the observation counts of columnMeta.csv = the manifest / truth observation total
  concept.sample          for sampled concepts of a partition: REQUIRED count = columnMeta patientCount, observation count (OBSERVATION_CROSS_COUNT)
                          = columnMeta observationCount
  union                   a patient of two consents is counted once (exact with --dataset, bounds and identities otherwise)
  global.layout           exactly one global partition (`global` or `_global`, of kind global), study partitions named like a study, and a release
                          manifest whose source.globals is `global`; anything else is a FAIL with the reason
  global.studies_consents the global partition has the concepts the open landing total is built from: the root \\_studies_consents\\, \\_consents\\,
                          \\_source_subject_id\\ and \\_source_sample_id\\ in its columnMeta; the root's patient count is the same on the authorized HPDS
                          (every partition), on the open HPDS (no consents) and as the open HPDS's total (and the manifest's global patients); no study-level
                          \\_studies_consents\\<study>\\ concept counts more than the root. A release without the root shows 0 on the open landing page
  global.served           the open HPDS (no consents) and the authorized HPDS (the consents of every study partition and the global partition's name)
                          both serve the sampled concepts of the global partition (a count above 0; the concepts only the global partition holds
                          when there are any). SKIP when no concept is sampled (--sample 0) and for the open side without --open
  consent.missing         a consent with no partition counts 0 (alone and next to a real one)
  consent.none            a query without consents is refused (no count is returned)
  open.*                  the open HPDS with no consents = every partition; with consents = those partitions; unknown consent = 0. The global
                          partition belongs to both: every partition means the study partitions and the global partition
  stigvar.open            no listed path (exact match) in the open HPDS's search, no listed concept answers there; one coverage row
  stigvar.control         the authorized HPDS does have the checked listed paths (INCONCLUSIVE when none can be checked, or one is missing)
  api.same                the query-service answers what the HPDS answers, query by query
  api.open                the website's open requests (fixtures/frontend: bodies, routes and headers of the frontend) through the query-service, against the
                          open-mode HPDS's own counts: the landing total (an empty CROSS_COUNT, read as the value under the root \\_studies_consents\\; an answer
                          without the root is a FAIL: the UI would show 0), and the explorer's filtered count for the first sampled concepts. A count is an
                          integer (= the HPDS's), "N ±V" (within V of it) or "< T" (the HPDS's count is below T); V and T are --obfuscation-threshold. With
                          --api, --open and --dict also the dictionary's concept total (> 0) and the dataset_id facet: a missing or empty category is a
                          FAIL (the page shows 0 studies); the difference between its entries and the partitions' studies is a PASS row that names the
                          counts and a few studies on each side, and with --dataset the entry count must equal the number of studies. SKIP without
                          --api or --open (the dictionary rows are SKIP without --dict, and absent without --api or --open)
  dict.consent            the dictionary's concepts for a consent filter belong to that consent's study (or are global/harmonized)
  dict.study_paths        per-study dictionary concept paths are a subset of the study's partition columnMeta paths
  dict.global_paths       global / harmonized dictionary paths (not under a study): a study row holds "N of M" and always passes (a study holds only
                          its share of a harmonized dataset); one row per dataset FAILs the paths found in no partition of the release, the global
                          partition included, and names the studies that hold none of them (also on a summary line)
  dict.unknown            a consent with no partition and no dataset returns no dictionary concepts

  genomic.*               with --genomic-dir (the HPDS runs the BDC genomic settings over a genomic directory laid out all/<group>/<chromosome>/):
                          preflight (the directory has study group and chromosome folders; the cause is named when it has none), startup (an HPDS
                          that is not up on such a directory is a FAIL with the cause from its log), config (the container runs
                          hpds.genomicProcessor.impl=localPatientDistributed over /opt/local/hpds/all/), patients (the genomic patients HPDS loaded =
                          the fixture's), variant_spec / info / combined (counts of variant-spec, variant-info and phenotype + genomic queries =
                          what the VCFs and the partitions' patients imply), consent (a genomic query is answered for the patients of the caller's
                          consents only; an unknown consent and no consents get nothing)
  --genomic-dir DIR / --genomic-manifest FILE   the genomic directory and the fixture's genomic.json. The counts per consent need the fixture's patients per
                          partition (built with GENOMIC_SPLIT_DIR); without them those checks are SKIPped with the reason
  --genomic-only          with --genomic-dir of a release: the genomic checks only (the other layers are one `not run` row; --genomic-manifest and --require
                          are refused). The consents sent with every genomic query come from the --store, never from the group list: every study partition
                          and the global partition (as the release gate composes them), or for one unpartitioned dataset directory every value of its
                          columnMeta.csv `\\_consents\\` concept, or with no columnMeta.csv the categoryValues the HPDS under test returns for a search of that concept (POST
                          /PIC-SURE/v3/search). The source and the number of consents are in a `genomic.consents` row, the summary and the scenario
  --consents-as-filter    with --genomic-only: the consents travel as authorizationFilters [{conceptPath: \\_consents\\, values}] and no userConsents (an HPDS
                          whose query model has no userConsents); the default body is unchanged
  --genomic-groups FILE   with --genomic-dir and no --genomic-expect: the consent groups to count in genomic.groups (one per line; blank lines and # comments ignored;
                          default the study partitions of a partitioned store). They name only the groups of that cross count, never the consents of the queries.
                          An unreadable file is INCONCLUSIVE and the cross count is not asked; a list of which no group is a value of \\_consents\\ is INCONCLUSIVE
  measure-only            --genomic-dir of a release with no --genomic-expect and no --genomic-manifest: every genomic query is asked and counted, nothing that
                          needs expectations is compared (those rows are SKIP `no expectations file`) and the result line says `genomic measured, not compared`.
                          That is not a gate result: the release gate always passes --genomic-expect. The gates that need none still apply (patients loaded > 0,
                          presence > 0, a gating 5xx is not a pass)
  --genomic-expect FILE   a real genomic release (genomic-expected.json, version 1, counts only) instead of the fixture's ids: genomic.patients, variant_spec, info,
                          combined and consent are SKIPped with that reason (never INCONCLUSIVE) and these run, the first five gating:
                          genomic.load      the HPDS log (whole): patients loaded + duplicates logged = patients_sum, duplicates <= cross_partition_patients_index,
                                            no duplicate line means none (a line saying 0 is wrong)
                          genomic.columns   INFO_COLUMN_LISTING names the info_columns
                          genomic.presence  a bounded filter, the union of the presence panel's genes, counts patients (> 0)
                          genomic.groups    CATEGORICAL_CROSS_COUNT of \\_consents\\ under that filter, asked with every study partition and the global one: FAIL a
                                            group only when no patient is visible and its index lists >= --genomic-min-group (default 50); visible above the
                                            index is a finding (its count is given), the shortfall (index - left out - visible) is information; a group that is
                                            not a value of \\_consents\\ is SKIP with the reason
                          genomic.open      the open HPDS does not return a count for a genomic filter
                          non-gating, PASS or SKIP with the reason, never INCONCLUSIVE: genomic.batch, genomic.chromosome and genomic.annotation (patients and
                          VARIANT_COUNT_FOR_QUERY per chromosome-panel gene, and per value of Variant_severity, Variant_class and Variant_frequency_as_text
                          within those genes; a VARIANT_COUNT HTTP 5xx is SKIP "service error"), genomic.fullscan (--genomic-full-scan: the release as a whole),
                          genomic.release (patients of the genomic data in no phenotype partition, known for the fixture only)
                          Every genomic query has a time budget (--genomic-budget 300 s gating, --genomic-grain-budget 120 s otherwise, --genomic-scan-budget 1800 s for all the non-gating ones together) and its time is recorded
                          (`seconds`): a gating query over it is INCONCLUSIVE on purpose, a non-gating one SKIP; after 3 non-gating queries over their budget the
                          rest of the scan is not asked. --genomic-panel-presence / --genomic-panel-chromosomes: TSV panels (default fixtures/genomic-panel-*.tsv).
                          Next to qa.json: genomic-release.csv, genomic-batch.csv, genomic-group.csv, genomic-chromosome.csv, genomic-annotation.csv

Exit 0 = every check PASS (SKIPs allowed), 1 = any FAIL, 2 = no FAIL but a check was INCONCLUSIVE or the setup was not usable.
Reports: DIR/qa.json and DIR/qa.tsv (default work/report/qa).

Provenance: the first lines name the commit of every service that is running (`services: hpds=<sha> query=<sha> dict=<sha>`, read from the
`local-stack.services-sha` label of the image of each running container; work/services.json, written by the make build, is only a cross-check
and a difference is printed as a warning), the tooling commit at this moment, and `tests:`, which names csvloader-partition-names only when
every running service is at that ref's commit (with `(tooling <sha>-dirty)` when tools/local-stack has uncommitted changes). `loader=<sha>` is
added when the run used a generated open columnMeta, and a loader at another commit then takes the label away. The same goes into qa.json
under summary.provenance.
"""
from __future__ import annotations

import argparse
import csv
import json
import os
import random
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import compare
import genomic
import pheno
import services_ref

PASS, FAIL, INCONCLUSIVE, SKIP = "PASS", "FAIL", "INCONCLUSIVE", "SKIP"
UNKNOWN_CONSENT = "unknown.c9"
UNKNOWN_DATASET = "unknown dataset"  # the case of the global paths whose concept has no dataset id
API_QUERY_PATH = "/hpds/auth/query/sync"
STUDIES_CONSENTS = "\\_studies_consents\\"
# what the website sends (the request bodies, routes and headers of the frontend, recorded with the commit they come from)
FRONTEND_FIXTURES = os.path.join(HERE, "fixtures", "frontend")
EXPLORER_CONCEPTS = 5  # concepts of the sample that api.open sends through the explorer request
GLOBAL_CONCEPTS = (STUDIES_CONSENTS, pheno.CONSENTS_PATH, "\\_source_subject_id\\", "\\_source_sample_id\\")
MAX_SHOWN = 3  # failures of one check listed on the console, and paths shown in a detail


# ----------------------------------------------------------------------------------------------------------------------------
# clients


class Client(compare.Hpds):
    """compare.Hpds plus what the battery needs: raw answers, observation counts and search."""

    consents_as_filter = False  # --consents-as-filter: the consents travel as an authorizationFilters entry on the consents concept, not as userConsents

    def post(self, path, body, timeout=60):
        req = urllib.request.Request(self.base_url + path, data=json.dumps(body).encode(), method="POST",
                                     headers=dict(self.headers, **{"Content-Type": "application/json"}))
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.status, r.read().decode(errors="replace")
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode(errors="replace")
        except Exception as e:  # noqa: BLE001
            return None, str(e)

    def get(self, path, timeout=60):
        req = urllib.request.Request(self.base_url + path, method="GET", headers=dict(self.headers))
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.status, r.read().decode(errors="replace")
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode(errors="replace")
        except Exception as e:  # noqa: BLE001
            return None, str(e)

    def query(self, consents, clause=None, result="COUNT", select=None, genomic_filters=None, timeout=60):
        if self.consents_as_filter:  # an HPDS whose query model has no userConsents
            q = {"authorizationFilters": [{"conceptPath": pheno.CONSENTS_PATH, "values": list(consents)}], "expectedResultType": result}
        else:  # the default body: userConsents first, then expectedResultType
            q = {"userConsents": [{"value": c} for c in consents], "expectedResultType": result}
        if clause is not None:
            q["phenotypicClause"] = clause
        if select is not None:
            q["select"] = list(select)
        if genomic_filters is not None:
            q["genomicFilters"] = list(genomic_filters)
        return self.post(self.path, {"query": q}, timeout)

    def patients(self, consents, clause=None, genomic_filters=None):
        """(count, None) or (None, why): None when the answer is not a count."""
        code, text = self.query(consents, clause, genomic_filters=genomic_filters)
        try:
            return int(text.strip()), None
        except ValueError:
            return None, f"HTTP {code}, not a count (body {len(text.strip())} bytes)"

    def observations(self, consents, concept):
        """The observation count of one concept over the patients of the consents, or (None, why)."""
        code, text = self.query(consents, None, "OBSERVATION_CROSS_COUNT", [concept])
        try:
            v = json.loads(text)[concept]
        except (ValueError, KeyError, TypeError):
            return None, f"HTTP {code}, no count for the concept"
        return (v, None) if isinstance(v, int) and v >= 0 else (None, f"observation count {v}")

    def search(self, term):
        """The concept paths a search for `term` returns, or None when the call failed."""
        _code, text = self.post("/PIC-SURE/v3/search", {"query": term})
        try:
            return set(json.loads(text)["results"]["phenotypes"])
        except (ValueError, KeyError, TypeError):
            return None

    def category_values(self, concept):
        """(values, None) or (None, why): the categoryValues of exactly this concept path in a search of the HPDS (POST /PIC-SURE/v3/search,
        results.phenotypes[<path>]); other results that merely contain the term are ignored."""
        code, text = self.post("/PIC-SURE/v3/search", {"query": concept})
        try:
            data = json.loads(text)["results"]["phenotypes"]
        except (ValueError, KeyError, TypeError):
            return None, f"the search for {concept} failed (HTTP {code}, no results.phenotypes)"
        entry = data.get(concept) if isinstance(data, dict) else None
        if not isinstance(entry, dict):
            return None, f"the search for {concept} does not return the concept"
        values = entry.get("categoryValues")
        if entry.get("categorical") is not True or not isinstance(values, list) or not [v for v in values if isinstance(v, str) and v]:
            return None, f"{concept} is not categorical or has no categoryValues in the search"
        return sorted({v for v in values if isinstance(v, str) and v}), None


def api_client(base, user_id):
    c = Client(base, path=API_QUERY_PATH, headers={"X-User-Id": user_id})
    return c


def frontend_request(name, fixtures=FRONTEND_FIXTURES):
    """(spec, body) of one request of fixtures/frontend/requests.json: the route and headers after the gateway, and the body template."""
    with open(os.path.join(fixtures, "requests.json"), encoding="utf-8") as f:
        spec = json.load(f)[name]
    body = spec["body"]
    if isinstance(body, str):
        with open(os.path.join(fixtures, body), encoding="utf-8") as f:
            body = json.load(f)
    return spec, body


def fill(template, **values):
    """A copy of a JSON template in which every string that is exactly `{name}` is replaced by values[name] (as it is: never parsed or escaped)."""
    if isinstance(template, dict):
        return {k: fill(v, **values) for k, v in template.items()}
    if isinstance(template, list):
        return [fill(v, **values) for v in template]
    if isinstance(template, str) and template.startswith("{") and template.endswith("}") and template[1:-1] in values:
        return values[template[1:-1]]
    return template


def open_request(base, name, concept=None):
    """POST the website's request `name` to the query-service at `base`, with the headers the gateway sends for it; (HTTP status, text)."""
    spec, body = frontend_request(name)
    host = urllib.parse.urlsplit(base).hostname or "localhost"
    headers = {k: v.replace("{host}", host) for k, v in spec["headers"].items() if k != "Content-Type"}
    if concept is not None:
        body = fill(body, conceptPath=concept)
    return Client(base, path=spec["route"], headers=headers).post(spec["route"], body)


BAND = re.compile(r"(\d+(?:,\d{3})*)\s*±\s*(\d+)")
BELOW = re.compile(r"<\s*(\d+)")


def parse_count(value):
    """The three shapes a count has on the open route: ("exact", n) for an integer (or digits as text), ("band", n, v) for the obfuscated
    "N ±V" and ("below", t) for "< T" (the threshold); None for anything else."""
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return ("exact", value) if value >= 0 else None
    if not isinstance(value, str):
        return None
    text = value.strip()
    if text.isdigit():
        return ("exact", int(text))
    m = BAND.fullmatch(text)
    if m:
        return ("band", int(m.group(1).replace(",", "")), int(m.group(2)))
    m = BELOW.fullmatch(text)
    return ("below", int(m.group(1))) if m else None


def shape(value):
    """What a value is, without showing it: its JSON type and, for a string, its length."""
    return f"a string of {len(value)} characters" if isinstance(value, str) else f"a {type(value).__name__}"


def judge_count(parsed, want, threshold):
    """(ok, why) for an open-route count against `want`, the open HPDS's own count of the same query: an integer must equal it, "N ±V" must be
    within V of it (the service's band for a total is the threshold itself), and "< T" is right only when `want` is below T; both carry the configured
    obfuscation threshold."""
    kind = parsed[0]
    if kind == "exact":
        return parsed[1] == want, f"the open route answered {parsed[1]}, the open HPDS counts {want}"
    if kind == "band":
        if parsed[2] != threshold:
            return False, f"the open route answered a band of ±{parsed[2]}, the obfuscation threshold is {threshold}"
        return abs(parsed[1] - want) <= parsed[2], f"the open route answered {parsed[1]} ±{parsed[2]}, the open HPDS counts {want}"
    t = parsed[1]
    if t != threshold:
        return False, f"the open route hides counts below {t}, the obfuscation threshold is {threshold}"
    return want < t, f"the open route answered < {t}, the open HPDS counts {want}"


def root_count(code, text):
    """(parsed count, None) of the root `\\_studies_consents\\` in the answer to a CROSS_COUNT, or (None, why) naming what is wrong: no answer,
    not a map, no root (the website reads 0 then), or a value that is not a count. Nothing of the body is shown but its size."""
    size = len((text or "").strip())
    if code is None:
        return None, f"no answer: {(text or '')[:80]}"
    if code != 200:
        return None, f"HTTP {code}, no count (body {size} bytes)"
    try:
        data = json.loads(text)
    except ValueError:
        return None, f"HTTP {code}, not JSON (body {size} bytes)"
    if not isinstance(data, dict):
        return None, f"HTTP {code}, {shape(data)} where a map of counts was expected (body {size} bytes)"
    if STUDIES_CONSENTS not in data:
        return None, f"missing root {STUDIES_CONSENTS}: the UI would show 0 (HTTP {code}, body {size} bytes, {len(data)} entries)"
    parsed = parse_count(data[STUDIES_CONSENTS])
    if parsed is None:
        return None, f"unparseable count under the root {STUDIES_CONSENTS}: {shape(data[STUDIES_CONSENTS])} (HTTP {code}, body {size} bytes)"
    return parsed, None


def dict_concepts(base, consents, page_size, max_pages):
    """(list of (dataset, path), total, truncated) from POST /concepts with a consent filter. Raises OSError when the service fails."""
    out, total, page = [], 0, 0
    while page < max_pages:
        req = urllib.request.Request(f"{base.rstrip('/')}/concepts?page_number={page}&page_size={page_size}",
                                     data=json.dumps({"consents": list(consents), "facets": [], "search": ""}).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                data = json.loads(r.read().decode())
        except Exception as e:
            raise OSError(f"dictionary /concepts failed: {e}") from e
        total = data.get("totalElements", 0)
        content = data.get("content") or []
        out += [(c.get("dataset"), c.get("conceptPath")) for c in content]
        page += 1
        if len(out) >= total or not content:
            break
    return out, total, len(out) < total


# ----------------------------------------------------------------------------------------------------------------------------
# sources of truth


def read_manifest(path):
    """partition -> {"patients": n, "observations": n, "kind": "study"|"global"} from a loader manifest (only the keys it has; no kind = study)."""
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    parts = data.get("partitions", [])
    if isinstance(parts, dict):
        parts = [dict(v, name=k) for k, v in parts.items()]
    out = {}
    for p in parts:
        name = p.get("name")
        if not name:
            continue
        e = {}
        if isinstance(p.get("patients"), int):
            e["patients"] = p["patients"]
        for k in ("observations", "observationsWritten"):
            if isinstance(p.get(k), int):
                e["observations"] = p[k]
        if p.get("kind") in ("study", "global"):
            e["kind"] = p["kind"]
        out[name] = e
    return out


GLOBAL_NAMES = ("global", "_global")
STUDY_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")


def manifest_globals(path):
    """"global" for a release manifest whose source.globals (or top-level globals) is `global`; None for a loader manifest, which has neither a
    source object nor the field. Anything else, absent or null in a release manifest included, raises ValueError."""
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    source = data.get("source")
    holder = source if isinstance(source, dict) else data
    if "globals" not in holder and not isinstance(source, dict):
        return None
    if holder.get("globals") != "global":
        raise ValueError(f"{os.path.basename(path)}: globals is {holder.get('globals')!r}; only `global` is supported (the other layouts were removed; "
                         "roll back to the local git tag pre-global-only-<branch> of the repository)")
    return "global"


def is_global(name, manifests):
    """The global partition: named exactly `global` or `_global`, or of kind global in a manifest (the name rules in layout_problems then say what is wrong)."""
    return name in GLOBAL_NAMES or any(m.get(name, {}).get("kind") == "global" for _, m in manifests)


def layout_problems(names, manifests):
    """(partition or None, reason) for what breaks the global layout: a partition named like the global partition but not exactly `global` or
    `_global`, a name that is neither, kind and name that disagree, no global partition, or more than one."""
    out = []
    for name in sorted(names):
        kinds = {m[name]["kind"] for _, m in manifests if "kind" in m.get(name, {})}
        if name in GLOBAL_NAMES:
            if kinds - {"global"}:
                out.append((name, f"named {name} but the manifest gives it kind {', '.join(sorted(kinds - {'global'}))}: the global partition has kind global"))
        elif name.lstrip("_").lower() == "global":
            out.append((name, f"{name} is not a valid partition name: the global partition is named exactly `global` or `_global`"))
        elif "global" in kinds:
            out.append((name, f"kind global but named {name}: the global partition is named `global` or `_global`"))
        elif not STUDY_NAME.match(name):
            out.append((name, f"{name} is not a valid study partition name ({STUDY_NAME.pattern})"))
    globs = [n for n in sorted(names) if is_global(n, manifests)]
    if not globs:
        out.append((None, "no global partition: the global layout requires one"))
    elif len(globs) > 1:
        out.append((None, f"two global partitions ({', '.join(globs)}): the global layout has exactly one"))
    return out


def read_store(store):
    """partition -> parsed columnMeta.csv (concept -> {observations, patients, ...}); partitions without the file map to None."""
    meta = {}
    if not os.path.isdir(store):
        return meta
    for name in sorted(os.listdir(store)):
        d = os.path.join(store, name)
        if not os.path.isdir(d):
            continue
        f = os.path.join(d, "columnMeta.csv")
        meta[name] = pheno.parse_column_meta(f) if os.path.isfile(f) else None
    return meta


def expectations(partitions, meta, manifests, truth):
    """partition -> {"patients": [(source, n)], "observations": [(source, n)]}."""
    exp = {}
    for p in partitions:
        e = {"patients": [], "observations": []}
        if truth and p in truth:
            e["patients"].append(("truth", len(truth[p].patients)))
            e["observations"].append(("truth", truth[p].observations()))
        for name, m in manifests:
            if p in m:
                for k in ("patients", "observations"):
                    if k in m[p]:
                        e[k].append((name, m[p][k]))
        if not e["patients"] and meta.get(p) and pheno.CONSENTS_PATH in meta[p]:
            e["patients"].append(("columnMeta \\_consents\\", meta[p][pheno.CONSENTS_PATH]["patients"]))
        exp[p] = e
    return exp


def read_stigvars(path):
    """The listed concept paths as a set: every lookup is exact and O(1), however long the list is."""
    with open(path, encoding="utf-8") as f:
        return frozenset(line.rstrip("\r\n") for line in f if line.strip() and not line.startswith("#"))


def listed(path, stigvars):
    """Exact match: only a path equal to a listed path is listed. A path below a listed path is not."""
    return path in stigvars


def spread(items, limit):
    """At most `limit` of the sorted items, evenly spaced: deterministic, and the same list gives the same sample. limit 0 = all."""
    items = sorted(items)
    if limit <= 0 or len(items) <= limit:
        return items
    return [items[i * len(items) // limit] for i in range(limit)]


def stratified(paths_studies, limit):
    """The paths to check, sorted: the smallest path of every study that has one (so no study goes unsampled), then evenly spaced paths of
    the rest up to `limit`. The total is max(limit, number of studies); limit 0 = all. paths_studies: {path: set of studies holding it}."""
    if limit <= 0 or len(paths_studies) <= limit:
        return sorted(paths_studies)
    picked, covered = set(), set()
    for study in sorted({st for sts in paths_studies.values() for st in sts}):
        if study in covered:
            continue
        path = min(p for p, sts in paths_studies.items() if study in sts)
        picked.add(path)
        covered |= paths_studies[path]
    rest = [p for p in paths_studies if p not in picked]
    return sorted(picked | (set(spread(rest, limit - len(picked))) if limit > len(picked) else set()))


# ----------------------------------------------------------------------------------------------------------------------------
# the battery


class Report:
    def __init__(self):
        self.results = []
        self.grains = None  # {grain: [row dicts]} of the genomic counts by grain: set by a run with --genomic-expect
        self.harmonized = {}  # {dataset: {"studies": n, "paths": n, "none": [study]}}: the global datasets the dictionary returned, set by check_dictionary

    def add(self, check, case, status, detail="", expected=None, got=None, seconds=None):
        row = {"check": check, "case": case, "status": status, "detail": detail, "expected": expected, "got": got}
        if seconds is not None:
            row["seconds"] = round(seconds, 2)
        self.results.append(row)

    def grain(self, name, **row):
        self.grains.setdefault(name, []).append(row)

    def eq(self, check, case, expected, got, why=None):
        if got is None:
            self.add(check, case, FAIL, why or "no count", expected, got)
        elif got == expected:
            self.add(check, case, PASS, "", expected, got)
        else:
            self.add(check, case, FAIL, f"expected {expected}, got {got}", expected, got)

    def counts(self):
        c = {PASS: 0, FAIL: 0, INCONCLUSIVE: 0, SKIP: 0}
        for r in self.results:
            c[r["status"]] += 1
        return c

    def exit_code(self):
        c = self.counts()
        return 1 if c[FAIL] else 2 if c[INCONCLUSIVE] else 0


def check_partitions(rep, hpds, parts, meta, exp):
    """parts: the study partitions and the global partition; each is counted through its own name as a consent."""
    for p in parts:
        got, why = hpds.patients([p])
        sources = exp[p]["patients"]
        if not sources:
            rep.add("partition.patients", p, INCONCLUSIVE, "no source of truth for the patient count (no truth, manifest or \\_consents\\ concept)", None, got)
        elif got is None:
            rep.add("partition.patients", p, FAIL, why, [n for _, n in sources], got)
        elif all(n == got for _, n in sources):
            rep.add("partition.patients", p, PASS, "", got, got)
        else:
            rep.add("partition.patients", p, FAIL, "expected " + ", ".join(f"{s}={n}" for s, n in sources) + f"; HPDS {got}", [n for _, n in sources], got)
        m = meta.get(p)
        sources = exp[p]["observations"]
        if m and sources:
            total = sum(c["observations"] for c in m.values())
            bad = [f"{s}={n}" for s, n in sources if n != total]
            rep.add("partition.observations", p, FAIL if bad else PASS, ("columnMeta.csv total " + str(total) + " differs from " + ", ".join(bad)) if bad else "", total if not bad else [n for _, n in sources], total)
        else:
            rep.add("partition.observations", p, SKIP, "no observation total to compare with" if m else "no columnMeta.csv")


def sample_concepts(parts, meta, n, rng):
    out = {}
    for p in parts:
        paths = sorted(meta.get(p) or {})
        out[p] = rng.sample(paths, min(n, len(paths)))
    return out


def check_concepts(rep, hpds, parts, meta, sample):
    for p in parts:
        if not meta.get(p):
            rep.add("concept.sample", p, INCONCLUSIVE, "no columnMeta.csv to sample concepts from")
            continue
        for path in sample[p]:
            m = meta[p][path]
            got, why = hpds.patients([p], compare.required(path))
            rep.eq("concept.sample", f"{p} patients {path}", m["patients"], got, why)
            got, why = hpds.observations([p], path)
            rep.eq("concept.sample", f"{p} observations {path}", m["observations"], got, why)


def check_studies_consents(rep, hpds, opn, glob, all_parts, meta, manifests):
    """The open landing total is the CROSS_COUNT of the root `\\_studies_consents\\` (the query-service adds every path under it to the select, the
    frontend shows the root's count): a global partition without the root shows 0. Counts only, and no random choice: every concept and every query is
    fixed by the store, so this check never moves the sampling of the others.

    a. the root and the other concepts the release is read through are in the global partition's columnMeta (one case each);
    b. with the root there, its patient count is the same on the authorized HPDS (every partition and the global one), on the open HPDS without
       consents and as the open HPDS's total with no clause, and equals the manifests' patients of the global partition;
    c. no study-level concept under the root counts more patients than the root (one case: how many were checked, the offenders by path).
    Without the root b and c are SKIPped: the missing root is the failure."""
    check = "global.studies_consents"
    for g in glob:
        concepts = meta.get(g)
        if not concepts:
            rep.add(check, g, INCONCLUSIVE, "no columnMeta.csv to look for the concepts in")
            continue
        for path in GLOBAL_CONCEPTS:
            if path in concepts:
                rep.add(check, f"{g} has {path}", PASS)
            elif path == STUDIES_CONSENTS:
                rep.add(check, f"{g} has {path}", FAIL, f"missing root {path}: the open UI total would be 0", path, None)
            else:
                rep.add(check, f"{g} has {path}", FAIL, f"missing {path} in the columnMeta of the global partition", path, None)
        if STUDIES_CONSENTS not in concepts:
            rep.add(check, f"{g} root count", SKIP, f"no root {STUDIES_CONSENTS} to count")
            rep.add(check, f"{g} study levels", SKIP, f"no root {STUDIES_CONSENTS} to compare with")
            continue
        clause = compare.required(STUDIES_CONSENTS)
        want, why = hpds.patients(list(all_parts) + [g], clause)
        if want is None:
            rep.add(check, f"{g} root count, authorized HPDS", FAIL, why or "no count", None, None)
        else:
            if want:
                rep.add(check, f"{g} root count, authorized HPDS", PASS, "every partition and the global partition", want, want)
            else:
                rep.add(check, f"{g} root count, authorized HPDS", FAIL, f"0 patients for {STUDIES_CONSENTS}: the open UI total would be 0", "> 0", want)
            if opn:
                got, why = opn.patients([], clause)
                rep.eq(check, f"{g} root count, open HPDS no consents", want, got, why)
                got, why = opn.patients([])
                rep.eq(check, f"{g} open total (no consents, no clause) = root count", want, got, why)
            else:
                rep.add(check, f"{g} root count, open HPDS", SKIP, "no open-mode HPDS (--open): only the authorized side is checked")
            for name, m in manifests:
                if "patients" in m.get(g, {}):
                    rep.eq(check, f"{g} root count = {name} patients", m[g]["patients"], want)
        levels = sorted(c for c in concepts if c.startswith(STUDIES_CONSENTS) and c != STUDIES_CONSENTS)
        if not levels:
            rep.add(check, f"{g} study levels", SKIP, f"no concept below {STUDIES_CONSENTS}")
        elif want is None:
            rep.add(check, f"{g} study levels", INCONCLUSIVE, "the root count was not answered")
        else:
            over = []
            for path in levels:
                got, why = hpds.patients([g], compare.required(path))
                if got is None or got > want:
                    over.append(f"{path} ({why or got})")
            rep.add(check, f"{g} study levels <= root ({len(levels)} concepts)", FAIL if over else PASS,
                    (f"{len(over)} of {len(levels)} count more than the root ({want}) or no count: " + "; ".join(over[:MAX_SHOWN])) if over else "",
                    f"<= {want}", len(over))


def check_global(rep, hpds, opn, glob, parts, meta, sample):
    """The global partition is served by the open HPDS (no consents) and by the authorized HPDS, asked with the consents of every study partition and
    the global partition's name: both count more than 0 patients for its sampled concepts. The concepts only the global partition holds are used when
    there are any, since a study partition could answer for the others."""
    elsewhere = {c for p in parts for c in meta.get(p) or {}}
    no_meta = [p for p in parts if not meta.get(p)]
    for g in glob:
        if not meta.get(g):
            rep.add("global.served", g, INCONCLUSIVE, "no columnMeta.csv to sample concepts from")
            continue
        if not sample[g]:
            rep.add("global.served", g, SKIP, "no concept is sampled (--sample 0)")
            continue
        for path in sample[g] if opn else ():
            got, why = opn.patients([], compare.required(path))
            ok = got is not None and got > 0
            rep.add("global.served", f"{g} open {path}", PASS if ok else FAIL, "" if ok else why or f"the open HPDS counts {got} patients for a concept of the global partition", ">0", got)
        if not opn:
            rep.add("global.served", f"{g} open", SKIP, "no open-mode HPDS (--open): only the authorized side is checked")
        only = [] if no_meta else spread([c for c in meta[g] if c not in elsewhere], len(sample[g]))
        for path in only or sample[g]:
            got, why = hpds.patients(list(parts) + [g], compare.required(path))
            ok = got is not None and got > 0
            rep.add("global.served", f"{g} authorized {path}", PASS if ok else FAIL, "" if ok else why or f"the authorized HPDS counts {got} patients for a concept of the global partition", ">0", got)


def pick_pairs(parts, truth, limit, rng):
    pairs = [(a, b) for i, a in enumerate(parts) for b in parts[i + 1:]]
    if len(pairs) <= limit:
        return pairs
    chosen = []
    if truth:  # prefer pairs that share a patient: that is where double counting would show
        shared = [pr for pr in pairs if truth[pr[0]].patients & truth[pr[1]].patients]
        chosen += rng.sample(shared, min(limit // 2 + 1, len(shared)))
    rest = [pr for pr in pairs if pr not in chosen]
    return chosen + rng.sample(rest, min(limit - len(chosen), len(rest)))


def check_union(rep, hpds, parts, meta, truth, limit, rng):
    if len(parts) < 2:
        rep.add("union", "all", INCONCLUSIVE, "fewer than two partitions")
        return
    shared_seen = 0
    for a, b in pick_pairs(parts, truth, limit, rng):
        case = f"{a} + {b}"
        got, why = hpds.patients([a, b])
        got_rev, _ = hpds.patients([b, a])
        pa, _ = hpds.patients([a])
        pb, _ = hpds.patients([b])
        if None in (got, got_rev, pa, pb):
            rep.add("union", case, FAIL, why or "a count was not answered", None, got)
            continue
        if truth and a in truth and b in truth:
            overlap = len(truth[a].patients & truth[b].patients)
            shared_seen += overlap > 0
            rep.eq("union", f"{case} exact (shared {overlap})", len(truth[a].patients | truth[b].patients), got)
            common = sorted(set(meta.get(a) or {}) & set(meta.get(b) or {}) & set(truth[a].concepts) & set(truth[b].concepts))
            if common:
                c = common[0]
                want = len(truth[a].concepts[c].patients | truth[b].concepts[c].patients)
                g, why = hpds.patients([a, b], compare.required(c))
                rep.eq("union", f"{case} exact on {c}", want, g, why)
        else:
            ok = max(pa, pb) <= got <= pa + pb
            rep.add("union", f"{case} bounds", PASS if ok else FAIL, "" if ok else f"{pa} and {pb} patients, union {got}", [max(pa, pb), pa + pb], got)
        rep.eq("union", f"{case} order", got, got_rev)
    dup, why = hpds.patients([parts[0], parts[0]])
    one, _ = hpds.patients([parts[0]])
    rep.eq("union", f"{parts[0]} twice", one, dup, why)
    allp, why = hpds.patients(parts)
    if truth:
        everyone = set().union(*(truth[p].patients for p in parts if p in truth))
        rep.eq("union", "all partitions exact", len(everyone), allp, why)
    elif allp is not None:
        singles = [hpds.patients([p])[0] for p in parts[:50]]
        ok = None not in singles and max(singles) <= allp
        rep.add("union", "all partitions bounds", PASS if ok else FAIL, "" if ok else f"all {allp}, largest single {max(s for s in singles if s is not None)}", None, allp)
    else:
        rep.add("union", "all partitions", FAIL, why)
    if truth and not shared_seen:
        rep.add("union", "shared patients", INCONCLUSIVE, "no picked pair shares a patient: double counting could not show")


def check_missing(rep, hpds, parts, sample):
    if UNKNOWN_CONSENT in parts:
        rep.add("consent.missing", "setup", INCONCLUSIVE, f"{UNKNOWN_CONSENT} is a partition")
        return
    got, why = hpds.patients([UNKNOWN_CONSENT])
    rep.eq("consent.missing", "no clause", 0, got, why)
    p = parts[0]
    one, _ = hpds.patients([p])
    both, why = hpds.patients([p, UNKNOWN_CONSENT])
    if one is None:
        rep.add("consent.missing", f"{p} + unknown", FAIL, "the real consent was not answered")
    else:
        rep.eq("consent.missing", f"{p} + unknown", one, both, why)
    for path in sample.get(p, [])[:1]:
        got, why = hpds.patients([UNKNOWN_CONSENT], compare.required(path))
        rep.eq("consent.missing", "REQUIRED concept", 0, got, why)
    # no consents at all: refused
    for case, clause in (("no clause", None), ("REQUIRED concept", compare.required(sample[p][0]) if sample.get(p) else None)):
        code, text = hpds.query([], clause)
        refused, why = refusal(code, text)
        rep.add("consent.none", case, PASS if refused else FAIL, why)


def refusal(code, text):
    """(True, note) for a clean refusal of a query without consents: an answer, not a count, not a server error, not a locked resource.
    A connection error, a 5xx or the 403 "Resource is locked" (no key loaded) say nothing about the consent rule."""
    if code is None:
        return False, f"no answer: {text[:80]}"
    if code >= 500:
        return False, f"HTTP {code}: a server error is not a refusal"
    if "locked" in text.lower():
        return False, f"HTTP {code}: the resource is locked (no key), which says nothing about consents"
    try:
        int(text.strip())
        return False, f"HTTP {code}: a query without consents was answered with a count"
    except ValueError:
        return True, f"HTTP {code}, no count"


def check_open(rep, hpds, opn, parts, sample, stigvars, everything=None):
    """everything: the study partitions and the global partition, which the open HPDS serves with no consents as the authorized HPDS serves them
    for all their consents."""
    skip = [p for p in parts]
    plain = {p: [c for c in sample.get(p, []) if not listed(c, stigvars)] for p in skip}
    allp, why_a = hpds.patients(everything or parts)
    got, why = opn.patients([])
    rep.eq("open.none", "no consents, no clause = all partitions", allp, got, why or why_a)
    for p in parts:
        want, _ = hpds.patients([p])
        got, why = opn.patients([p])
        rep.eq("open.consents", f"{p} no clause", want, got, why)
    for p in parts:
        for c in plain[p][:1]:
            want, _ = hpds.patients([p], compare.required(c))
            got, why = opn.patients([p], compare.required(c))
            rep.eq("open.consents", f"{p} REQUIRED {c}", want, got, why)
    firsts = [(p, plain[p][0]) for p in parts if plain[p]]
    for p, c in firsts[:5]:
        want, _ = hpds.patients(everything or parts, compare.required(c))
        got, why = opn.patients([], compare.required(c))
        rep.eq("open.none", f"no consents REQUIRED {c}", want, got, why)
    got, why = opn.patients([UNKNOWN_CONSENT])
    rep.eq("open.consents", "unknown consent", 0, got, why)


def check_stigvars(rep, hpds, opn, stigvars, parts, meta, limit=200):
    """Listed paths are matched exactly (a path below a listed path is not listed). Of the listed paths that are in the partitions' columnMeta,
    at most max(`limit`, the number of studies) (0 = all) are checked, at least one per study and the rest evenly spaced in sorted order: each must not be in the open search (the search is the whole
    path, and only that exact path counts as a hit), and the open HPDS must count nothing on it. The authorized HPDS is the control: it must
    have the checked paths, else the check proves nothing for them (INCONCLUSIVE). One summary row reports the coverage, with the listed paths
    that are in no partition (informational)."""
    have_meta = any(meta.get(p) for p in parts)
    studies = {}  # listed path of the partitions -> the studies of the partitions that hold it
    for p in parts:
        for c in meta.get(p) or {}:
            if listed(c, stigvars):
                studies.setdefault(c, set()).add(pheno.study_of(p))
    if have_meta:
        candidates = len(studies)
        checked = stratified(studies, limit)
        coverage = (f"{len(stigvars)} listed, {len(studies)} in the partitions, {len(stigvars) - len(studies)} in no examined partition (not checked), "
                    f"{len(checked)} checked")
    else:
        candidates = len(stigvars)
        checked = spread(stigvars, limit)
        rep.add("stigvar.open", "concepts of the partitions", INCONCLUSIVE, "no columnMeta.csv to find the listed concepts in: a sample of the list was searched")
        coverage = f"{len(stigvars)} listed, which of them are in the partitions is unknown (no columnMeta.csv), {len(checked)} of the list searched"
    if len(checked) < candidates:
        coverage += f": at least one path per study, the rest evenly spaced in the sorted paths, up to --stigvar-limit {limit} (0 = all)"
    for s in checked:
        hits = opn.search(s)
        if hits is None:
            rep.add("stigvar.open", f"search {s}", INCONCLUSIVE, "the open search did not answer")
        else:
            bad = s in hits
            rep.add("stigvar.open", f"search {s}", FAIL if bad else PASS, "the listed path is in the open search" if bad else "", 0, int(bad))
        control = hpds.search(s)
        if control is None:
            rep.add("stigvar.control", s, INCONCLUSIVE, "the authorized search did not answer")
        elif s in control:
            rep.add("stigvar.control", s, PASS, "the path is in the authorized search")
        else:
            rep.add("stigvar.control", s, INCONCLUSIVE, "the listed path is not in the authorized search: the open check proves nothing for it")
        if have_meta:
            got, _ = opn.patients([], compare.required(s))
            if got is None:
                rep.add("stigvar.open", f"query {s}", INCONCLUSIVE, "the open HPDS did not answer the query")
            else:
                rep.add("stigvar.open", f"query {s}", FAIL if got else PASS, f"the open HPDS counted {got} patients on a listed concept" if got else "", 0, got)
    if not checked:
        rep.add("stigvar.control", "listed paths", INCONCLUSIVE, f"no listed path to check ({coverage}): the open check proves nothing")
    rep.add("stigvar.open", "coverage", SKIP, coverage)


def check_api(rep, hpds, api, parts, meta, sample):
    cases = []
    for p in parts[:5]:
        cases.append((f"{p} no clause", [p], None, None))
        for c in sample.get(p, [])[:1]:
            cases.append((f"{p} REQUIRED {c}", [p], compare.required(c), None))
            cases.append((f"{p} observations {c}", [p], None, c))
    if len(parts) >= 2:
        cases.append(("two partitions", parts[:2], None, None))
    cases.append(("all partitions", parts, None, None))
    cases.append(("unknown consent", [UNKNOWN_CONSENT], None, None))
    cases.append(("no consents", [], None, None))
    for name, consents, clause, obs in cases:
        if obs:
            want, _ = hpds.observations(consents, obs)
            got, why = api.observations(consents, obs)
        else:
            want, _why_w = hpds.patients(consents, clause)
            got, why = api.patients(consents, clause)
        if want is None:  # the HPDS refused: the API must not turn that into a count
            rep.add("api.same", name, PASS if got is None else FAIL, "" if got is None else f"HPDS did not answer a count, the API answered {got}", want, got)
        else:
            rep.eq("api.same", name, want, got, why)


def explorer_concepts(sample, limit=EXPLORER_CONCEPTS):
    """The first `limit` concepts of the sample already drawn, in its order (partition by partition), each once. No new draw."""
    seen = []
    for concepts in sample.values():
        for c in concepts:
            if c not in seen:
                seen.append(c)
    return seen[:limit]


def check_open_route(rep, opn, api, sample, threshold):
    """The website's open requests through the query-service (the way the landing page and the explorer ask), against the open HPDS's own counts.
    The landing page sends an empty CROSS_COUNT and reads the value under the root `\\_studies_consents\\`: an answer without the root shows 0 and no
    error. A count is the integer, "N ±V" (within V of the HPDS's count) or "< T" (the HPDS's count is below T). Counts and HTTP status only."""
    check = "api.open"
    if not api or not opn:
        why = "no query-service (--api)" if not api else "no open-mode HPDS (--open) to compare with"
        rep.add(check, "landing", SKIP, why)
        rep.add(check, "explorer", SKIP, why)
        return
    asks = [("landing", "open-landing", None)] + [(f"explorer {c}", "open-explorer", c) for c in explorer_concepts(sample)]
    if len(asks) == 1:
        rep.add(check, "explorer", SKIP, "no concept is sampled (--sample 0)")
    for case, name, concept in asks:
        code, text = open_request(api.base_url, name, concept)
        parsed, why = root_count(code, text)
        if parsed is None:
            rep.add(check, case, FAIL, why)
            continue
        want, why = opn.patients([], compare.required(concept if concept else STUDIES_CONSENTS))
        if want is None:
            rep.add(check, case, INCONCLUSIVE, f"the open HPDS did not answer a count: {why}")
            continue
        ok, why = judge_count(parsed, want, threshold)
        rep.add(check, case, PASS if ok else FAIL, "" if ok else why, want, parsed[1] if parsed[0] != "below" else f"< {parsed[1]}")


def names_of(names, limit=MAX_SHOWN):
    shown = sorted(names)[:limit]
    return ", ".join(shown) + (", ..." if len(names) > limit else "")


def check_open_dictionary(rep, base, studies, exact=False):
    """The dictionary calls of the open landing page: the concept total (page 1, size 1) is above 0, and the dataset_id facet category has entries.
    The page shows the number of entries as its number of studies, so a missing category or one without entries is the failure (the page shows 0).
    `studies`: the study refs of the partitions. A real dictionary also lists studies this release does not have (and harmonized datasets), so the
    difference is a PASS row that gives the counts and a few names on each side; only with `exact` (a synthetic dictionary built from the same input)
    must the number of entries equal the number of studies."""
    check = "api.open"
    if not base:
        rep.add(check, "dictionary", SKIP, "no dictionary (--dict)")
        return
    spec, body = frontend_request("dictionary")
    client = Client(base, path="", headers={k: v for k, v in spec["headers"].items() if k != "Content-Type"})
    answers = []
    for route in spec["route"]:
        code, text = client.post(route, body)
        try:
            answers.append((code, len(text.strip()), json.loads(text) if code == 200 else None))
        except ValueError:
            answers.append((code, len(text.strip()), None))
    (code, size, concepts), (fcode, fsize, facets) = answers
    if code is None or fcode is None:
        rep.add(check, "dictionary", INCONCLUSIVE, "the dictionary did not answer")
        return
    total = concepts.get("totalElements") if isinstance(concepts, dict) else None
    if not isinstance(total, int) or isinstance(total, bool):
        rep.add(check, "dictionary concepts", FAIL, f"no concept total (HTTP {code}, body {size} bytes)")
    else:
        rep.add(check, "dictionary concepts", PASS if total > 0 else FAIL, "" if total > 0 else "the dictionary has no concept: the landing page would show 0", "> 0", total)
    entries = None
    if isinstance(facets, list):
        for category in facets:
            if isinstance(category, dict) and category.get("name") == "dataset_id" and isinstance(category.get("facets"), list):
                entries = [f.get("name") for f in category["facets"] if isinstance(f, dict) and isinstance(f.get("name"), str)]
    if entries is None:
        rep.add(check, "dictionary studies", FAIL, f"no dataset_id facet category (HTTP {fcode}, body {fsize} bytes): the landing page would show 0 studies", ">= 1", None)
    elif not entries:
        rep.add(check, "dictionary studies", FAIL, "the dataset_id facet category has no entry: the landing page would show 0 studies", ">= 1", 0)
    elif exact:
        rep.eq(check, "dictionary studies", len(studies), len(entries), None)
    else:
        extra, absent = set(entries) - set(studies), set(studies) - set(entries)
        note = f"{len(entries)} dataset_id entries, {len(studies)} studies in the partitions"
        if extra:
            note += f"; {len(extra)} only in the dictionary ({names_of(extra)})"
        if absent:
            note += f"; {len(absent)} only in the partitions ({names_of(absent)})"
        rep.add(check, "dictionary studies", PASS, note, ">= 1", len(entries))


def check_dictionary(rep, base, parts, meta, page_size, max_pages, all_parts=None, glob=()):
    """parts: the partitions under test; all_parts: every study partition (default: parts): studies, and so what counts as another study's
    concept, are classified against all of them, so a sampled run does not take a study it did not sample for a global dataset; glob: the
    global partitions, which are no study but whose paths count for the global datasets (each shared by the studies that return it)."""
    studies = {}
    for p in all_parts or parts:
        studies.setdefault(pheno.study_of(p), []).append(p)
    shared = {}  # global dataset -> {"studies": {study: the paths its consents returned}}
    cut = set()  # studies whose fetch was cut by --dict-max-pages
    paths_of = {s: set().union(*[set(meta.get(p) or {}) for p in ps]) for s, ps in studies.items()}
    no_meta = {s: [p for p in ps if not meta.get(p)] for s, ps in studies.items()}
    try:
        for s in sorted({pheno.study_of(p) for p in parts}):
            ps = studies[s]
            study_concepts, global_concepts, leaks, total, trunc = [], [], 0, 0, False
            fetched, total, trunc = dict_concepts(base, ps, page_size, max_pages)
            if trunc:
                cut.add(s)
            for ds, path in fetched:
                if ds == s:
                    study_concepts.append(path)
                elif ds in studies:
                    leaks += 1
                else:
                    global_concepts.append(path)
                    of = shared.setdefault(ds or UNKNOWN_DATASET, {"studies": {}})
                    of["studies"].setdefault(s, set()).add(path)
            note = f" (sampled {len(fetched)} of {total})" if trunc else ""
            rep.add("dict.consent", s, FAIL if leaks else PASS if study_concepts else INCONCLUSIVE,
                    f"{leaks} concept(s) of another study returned for the consents of {s}" if leaks else "" if study_concepts else f"no dictionary concept for {s}", 0, leaks)
            if no_meta[s]:
                why = f"no columnMeta.csv for {len(no_meta[s])} of {len(ps)} partitions of {s} (a release's partitions/ has none): give --columnmeta-root"
                rep.add("dict.study_paths", s, INCONCLUSIVE, why)
                rep.add("dict.global_paths", s, INCONCLUSIVE, why)
                for p in ps:
                    fetched, _, _ = dict_concepts(base, [p], page_size, 1)
                    other = sum(1 for ds, _ in fetched if ds != s and ds in studies)
                    rep.add("dict.consent", p, FAIL if other else PASS, f"{other} concept(s) of another study" if other else "", 0, other)
                continue
            missing = sorted(set(study_concepts) - paths_of[s])
            rep.add("dict.study_paths", s, FAIL if missing else PASS if study_concepts else INCONCLUSIVE,
                    (f"{len(missing)} of {len(set(study_concepts))} dictionary paths are not in the partitions: " + "; ".join(missing[:MAX_SHOWN])) if missing else ("" if study_concepts else "no dictionary concepts") + note,
                    0, len(missing))
            if global_concepts:
                wanted = set(global_concepts)
                held = len(wanted & paths_of[s])
                rep.add("dict.global_paths", s, PASS, f"holds {held} of {len(wanted)} global paths" + note, len(wanted), held)
            else:
                rep.add("dict.global_paths", s, SKIP, "the dictionary returned no global or harmonized concept for the consents of " + s)
            for p in ps:  # a single consent: only that study's (and global) concepts
                fetched, _, _ = dict_concepts(base, [p], page_size, 1)
                other = sum(1 for ds, _ in fetched if ds != s and ds in studies)
                rep.add("dict.consent", p, FAIL if other else PASS, f"{other} concept(s) of another study" if other else "", 0, other)
        check_shared_paths(rep, shared, list(all_parts or parts) + list(glob), meta, paths_of, len({pheno.study_of(p) for p in parts}), cut)
        fetched, _, _ = dict_concepts(base, [UNKNOWN_CONSENT], page_size, 1)
        rep.add("dict.unknown", UNKNOWN_CONSENT, FAIL if fetched else PASS, f"{len(fetched)} concept(s) returned for a consent with no partition" if fetched else "", 0, len(fetched))
    except OSError as e:
        rep.add("dict.consent", "service", INCONCLUSIVE, str(e))


def check_shared_paths(rep, shared, every, meta, paths_of, tested, cut=()):
    """One dict.global_paths row per global dataset: each path the dictionary returned for any tested study is in some partition's columnMeta,
    taken over every partition (the global ones too), whatever the sample. A study holds only its share of a harmonized dataset, so what a
    study lacks is not a failure; the studies that hold none of it are named, in the row and in rep.harmonized."""
    cols = {p: set(meta.get(p) or {}) for p in every}
    found = set().union(*cols.values()) if cols else set()
    no_meta = [p for p in every if not cols[p]]
    for ds in sorted(shared):
        held = shared[ds]["studies"]
        paths = set().union(*held.values())
        lost = sorted(paths - found)
        # a study with partitions lacking a columnMeta, or whose fetch was cut, cannot be told to hold none
        none = sorted(s for s in held if s in paths_of and s not in cut and not (paths & paths_of[s]) and not any(p in no_meta for p in every if pheno.study_of(p) == s))
        rep.harmonized[ds] = {"studies": len(held), "paths": len(paths), "none": none}
        tail = f"; from {len(held)} of {tested} studies" + (f"; studies holding none: {', '.join(none)}" if none else "")
        if cut:
            tail += f"; the fetch was cut by --dict-max-pages for {len(cut)} studies"
        if not lost:
            rep.add("dict.global_paths", ds, PASS, f"all {len(paths)} global paths are in the partitions" + tail, 0, 0)
        elif no_meta:
            rep.add("dict.global_paths", ds, INCONCLUSIVE, f"{len(lost)} of {len(paths)} global paths are in no columnMeta, and {len(no_meta)} partitions have none ({names_of(no_meta)}): give --columnmeta-root" + tail, 0, len(lost))
        else:
            rep.add("dict.global_paths", ds, FAIL, f"{len(lost)} of {len(paths)} global paths are in no partition: " + "; ".join(lost[:MAX_SHOWN]) + tail, 0, len(lost))


# ----------------------------------------------------------------------------------------------------------------------------
# genomic data of the authorized HPDS (--genomic-dir): the BDC settings (hpds.genomicProcessor.impl=localPatientDistributed over
# /opt/local/hpds/all/, laid out all/<group>/<chromosome>/), a fixture built by genomic.py and the answers it implies


STARTUP_NPE = 'Cannot invoke "java.util.Collection.size()" because "c" is null'


def container_logs(container):
    """The whole log of a container, or None when docker or the container is not there (the seam of the startup diagnosis and of the patient count:
    the line HPDS logs at start must not scroll out of a tail)."""
    try:
        r = subprocess.run(["docker", "logs", container], check=False, capture_output=True, text=True, timeout=120)
    except (OSError, subprocess.SubprocessError):
        return None
    return r.stdout + r.stderr if r.returncode == 0 else None


def container_state(container):
    """{"running": bool, "exit": int} of a container (a stopped one too), or None when docker or the container is not there."""
    try:
        r = subprocess.run(["docker", "inspect", "-f", "{{.State.Running}} {{.State.ExitCode}}", container], check=False, capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.SubprocessError):
        return None
    parts = r.stdout.split()
    if r.returncode != 0 or len(parts) != 2:
        return None
    return {"running": parts[0] == "true", "exit": int(parts[1])}


def scenario_label(args):
    """Which scenario this run is, for the result line: phenotype only, or phenotype + genomic with what the genomic directory holds."""
    if not getattr(args, "genomic_dir", None):
        return "phenotype only (no genomic processor)"
    if not os.path.isdir(args.genomic_dir):
        state = "genomic data directory does not exist"
    else:
        groups, chromosomes = genomic.summary(args.genomic_dir)
        state = f"{groups} study group(s), {chromosomes} chromosome folder(s)" if groups else genomic.NO_FOLDERS
    return f"{result_label(args)} ({genomic.IMPL} over {genomic.CONTAINER_DIR}; {state})"


def measure_only(args):
    """A genomic run of a real release with no expectations file: every genomic query is asked and counted, nothing that needs expectations is compared.
    The fixture path (--genomic-manifest) is never measure-only."""
    return bool(getattr(args, "genomic_dir", None)) and not getattr(args, "genomic_expect", None) and not getattr(args, "genomic_manifest", None)


def result_label(args):
    """The label of the result line (QA PASS [label]) and the start of summary.scenario."""
    if not getattr(args, "genomic_dir", None):
        return "phenotype only"
    only = getattr(args, "genomic_only", False)
    if measure_only(args):
        return "genomic only, measured, not compared" if only else "phenotype + genomic, genomic measured, not compared"
    return "genomic only" if only else "phenotype + genomic"


def startup_failure(args, logs):
    """Why a genomic HPDS that is not UP is not up, from its log, or None when the log does not say (or cannot be read)."""
    text = logs(args.hpds_container) if getattr(args, "hpds_container", None) else None
    if not text:
        return None
    if STARTUP_NPE in text:
        return ("the log shows a NullPointerException in GenomicProcessorPatientMergingParentImpl.initializePatientIds: no genomic patient "
                "ids, because the genomic data directory has no dataset folders (or a study group folder has no chromosome folders)")
    errors = [ln.strip() for ln in text.splitlines() if "Caused by" in ln or "APPLICATION FAILED" in ln]
    return ("the log ends with: " + errors[-1][:200]) if errors else None


def genomic_preflight(rep, args):
    """FAIL rows for what the mounted genomic directory lacks; the same check make runs before it starts HPDS."""
    found = genomic.problems(args.genomic_dir)
    for why in found:
        rep.add("genomic.preflight", args.genomic_dir, FAIL, why)
    if not found:
        groups, chromosomes = genomic.summary(args.genomic_dir)
        rep.add("genomic.preflight", args.genomic_dir, PASS, f"{groups} study group(s), {chromosomes} chromosome folder(s)" + "".join(f"; warning: {w}" for w in genomic.warnings(args.genomic_dir)))
    return found


def option(text, name):
    m = re.search(rf"-D{re.escape(name)}=(\S+)", text or "")
    return m.group(1) if m else None


def check_genomic_config(rep, args, env_inspect):
    """The container runs the BDC genomic settings (set explicitly, or by profile bdc-auth-dev): otherwise a run named for them says nothing."""
    if not getattr(args, "hpds_container", None):
        rep.add("genomic.config", "container", SKIP, "no --hpds-container to read the settings from")
        return
    try:
        env = env_inspect(args.hpds_container) or []
    except Exception as e:  # noqa: BLE001
        rep.add("genomic.config", args.hpds_container, INCONCLUSIVE, f"cannot inspect the container: {e}")
        return
    kv = dict(e.split("=", 1) for e in env if "=" in e)
    if "bdc-auth-dev" in (kv.get("SPRING_PROFILES_ACTIVE") or "").split(","):
        rep.add("genomic.config", "profile", PASS, "profile bdc-auth-dev")
        return
    opts = kv.get("JAVA_OPTS", "")
    impl = option(opts, "hpds.genomicProcessor.impl")
    where = option(opts, "HPDS_GENOMIC_DATA_DIRECTORY") or kv.get("HPDS_GENOMIC_DATA_DIRECTORY")
    ok = impl == genomic.IMPL and (where or "").rstrip("/") == genomic.CONTAINER_DIR.rstrip("/")
    rep.add("genomic.config", args.hpds_container, PASS if ok else FAIL,
            "" if ok else f"hpds.genomicProcessor.impl={impl}, HPDS_GENOMIC_DATA_DIRECTORY={where}; the BDC authorized HPDS runs "
                          f"{genomic.IMPL} over {genomic.CONTAINER_DIR}",
            f"{genomic.IMPL} {genomic.CONTAINER_DIR}", f"{impl} {where}")


def check_genomic_patients(rep, args, manifest, logs):
    """The patients HPDS loaded from the genomic stores (its own log line, read from the whole log) equal the fixture's."""
    text = logs(args.hpds_container) if getattr(args, "hpds_container", None) else None
    if text is None:
        rep.add("genomic.patients", "log", INCONCLUSIVE, "the HPDS log cannot be read, so the genomic patient count is not known")
        return
    seen = re.findall(r"(\d+) patient ids loaded from patient partitions", text)
    if not seen:
        rep.add("genomic.patients", "log", FAIL, "the log has no 'patient ids loaded from patient partitions' line: no genomic processor started")
        return
    rep.eq("genomic.patients", "patients in the genomic stores", manifest["patients"], int(seen[-1]))


def granted(members, consents):
    out = set()
    for c in consents:
        out |= set(members.get(c, ()))
    return out


def four_part(spec):
    return ",".join(spec.split(",")[:4])


NO_MEMBERS = ("the fixture was built without the phenotype patients (no GENOMIC_SPLIT_DIR), so which patients each consent grants is not known; "
              "the counts per consent are not checked")


def check_genomic_queries(rep, hpds, parts, manifest, args):
    """Variant-spec, variant-info and combined queries against what the VCFs say, with consent scoping: a genomic filter alone is answered
    for the patients of the caller's consents only (genomic data is not partitioned by consent; the phenotype partitions scope it). The counts that
    need to know which patients each consent grants are skipped (with the reason) when the fixture was built without that."""
    variants = manifest["variants"]
    members = {p: ids for p, ids in (manifest.get("members") or {}).items() if p in parts}
    exact = bool(members)
    chosen = spread([v["spec"] for v in variants], args.genomic_variants)
    carr = {v["spec"]: genomic.carriers_of(v) for v in variants}
    everyone = granted(members, list(members))
    grant = {p: granted(members, [p]) for p in members}

    def spec_filter(spec, zygosities=None):
        f = {"key": spec}
        if zygosities:
            f["values"] = list(zygosities)
        return [f]

    # variant spec, one record at a time, for all consents and for each partition
    for spec in chosen:
        if not exact:
            got, why = hpds.patients(parts, genomic_filters=spec_filter(spec))
            bound = got is not None and got <= len(carr[spec])
            rep.add("genomic.variant_spec", f"{spec} all consents (bound)", PASS if bound else FAIL,
                    why or ("" if bound else f"{got} patients for {len(carr[spec])} carriers"), f"<= {len(carr[spec])}", got)
            continue
        got, why = hpds.patients(sorted(members), genomic_filters=spec_filter(spec))
        rep.eq("genomic.variant_spec", f"{spec} all consents", len(carr[spec] & everyone), got, why)
        for p in sorted(members):
            got, why = hpds.patients([p], genomic_filters=spec_filter(spec))
            rep.eq("genomic.variant_spec", f"{spec} {p}", len(carr[spec] & grant[p]), got, why)
    if not exact:
        rep.add("genomic.variant_spec", "counts per consent", SKIP, NO_MEMBERS)
    # one zygosity, and the four-part spec (every record with that position and alleles)
    with_hom = next((v for v in variants if v["hom"]), None)
    if with_hom and exact:
        got, why = hpds.patients(sorted(members), genomic_filters=spec_filter(with_hom["spec"], ["1/1"]))
        rep.eq("genomic.variant_spec", f"{with_hom['spec']} homozygous only", len(set(with_hom["hom"]) & everyone), got, why)
    if exact:
        for key in sorted({four_part(v["spec"]) for v in variants})[:4]:
            union = set().union(*(carr[v["spec"]] for v in variants if four_part(v["spec"]) == key))
            got, why = hpds.patients(sorted(members), genomic_filters=spec_filter(key))
            rep.eq("genomic.variant_spec", f"{key} (every record)", len(union & everyone), got, why)
    # variant info: the columns are listed, a category filter finds the carriers of the variants that have the value
    code, text = hpds.query(parts, None, "INFO_COLUMN_LISTING")
    try:
        listed = {c["key"] for c in json.loads(text)}
    except (ValueError, KeyError, TypeError):
        listed = None
    wanted = {k for v in variants for k in v["info"]}
    if listed is None:
        rep.add("genomic.info", "INFO_COLUMN_LISTING", FAIL, f"HTTP {code}: no list of info columns")
    else:
        missing = sorted(wanted - listed)
        rep.add("genomic.info", "INFO_COLUMN_LISTING", FAIL if missing else PASS, f"missing columns: {', '.join(missing)}" if missing else "", sorted(wanted), sorted(listed & wanted))
    genes = sorted({v["info"]["Gene_with_variant"] for v in variants if "Gene_with_variant" in v["info"]})
    for gene in genes:
        match = [v for v in variants if v["info"].get("Gene_with_variant") == gene]
        got, why = hpds.patients(sorted(members) or parts, genomic_filters=[{"key": "Gene_with_variant", "values": [gene]}])
        if exact:
            rep.eq("genomic.info", f"Gene_with_variant={gene}", len(set().union(*(carr[v["spec"]] for v in match)) & everyone), got, why)
        else:
            bound = len(set().union(*(carr[v["spec"]] for v in match)))
            ok = got is not None and got <= bound
            rep.add("genomic.info", f"Gene_with_variant={gene} (bound)", PASS if ok else FAIL, why or ("" if ok else f"{got} patients for {bound} carriers"), f"<= {bound}", got)
    pair = next(((g, s) for g in genes for s in sorted({v["info"].get("Variant_severity") for v in variants if v["info"].get("Gene_with_variant") == g} - {None})), None)
    if pair and exact:
        match = [v for v in variants if v["info"].get("Gene_with_variant") == pair[0] and v["info"].get("Variant_severity") == pair[1]]
        got, why = hpds.patients(sorted(members), genomic_filters=[{"key": "Gene_with_variant", "values": [pair[0]]}, {"key": "Variant_severity", "values": [pair[1]]}])
        rep.eq("genomic.info", f"Gene_with_variant={pair[0]} and Variant_severity={pair[1]}", len(set().union(*(carr[v["spec"]] for v in match)) & everyone), got, why)
    # phenotype and genomic filters together: the concepts of the manifest (the fixture's patients that have them), each partition's best one
    concepts = manifest.get("concepts") or {}
    if not (exact and concepts):
        rep.add("genomic.combined", "phenotype + genomic", SKIP, NO_MEMBERS if not exact else "the manifest has no phenotype concepts of the fixture's patients")
    else:
        done = 0
        for p in sorted(members):
            if p not in concepts or done >= args.genomic_combined:
                continue
            best = None
            for path, ids in concepts[p].items():
                have = set(ids) & grant[p]
                for spec, c in carr.items():
                    n = len(c & have)
                    if n and (best is None or n > best[0]):
                        best = (n, path, spec)
            if best is None:
                continue
            n, path, spec = best
            got, why = hpds.patients([p], compare.required(path), spec_filter(spec))
            rep.eq("genomic.combined", f"{p} REQUIRED + {spec}", n, got, why)
            done += 1
        if not done:
            rep.add("genomic.combined", "phenotype + genomic", INCONCLUSIVE, "no concept of any partition is shared with a carrier of any fixture variant")
    # consent scoping: a caller with the consents of one partition gets the carriers inside it, not those of the other partitions
    if not exact:
        rep.add("genomic.consent", "scoping", SKIP, NO_MEMBERS)
    else:
        shown = 0
        for p in sorted(members):
            sv = genomic.scoping_variant(variants, members, [p])
            if not sv:
                continue
            v, inside, outside = sv
            got, why = hpds.patients([p], genomic_filters=spec_filter(v["spec"]))
            rep.eq("genomic.consent", f"{p}: {inside} carrier(s) of {v['spec']} inside, {outside} in other partitions not counted", inside, got, why)
            shown += 1
        names = sorted(members)
        if len(names) >= 3:
            sv = genomic.scoping_variant(variants, members, names[:2])
            if sv:
                v, inside, outside = sv
                got, why = hpds.patients(names[:2], genomic_filters=spec_filter(v["spec"]))
                rep.eq("genomic.consent", f"{' + '.join(names[:2])}: {inside} inside, {outside} in the other partitions not counted", inside, got, why)
                shown += 1
        if not shown:
            rep.add("genomic.consent", "scoping", INCONCLUSIVE, "no fixture variant has carriers inside a partition and in another one: a cross-partition leak could not show")
    spec = chosen[0]
    got, why = hpds.patients([UNKNOWN_CONSENT], genomic_filters=spec_filter(spec))
    rep.eq("genomic.consent", f"{UNKNOWN_CONSENT} (no partition)", 0, got, why)
    code, text = hpds.query([], None, genomic_filters=spec_filter(spec))
    refused, note = refusal(code, text)
    rep.add("genomic.consent", "no consents", PASS if refused else FAIL, note)


# ----------------------------------------------------------------------------------------------------------------------------
# a real genomic release (--genomic-expect): the expectations of genomic-expected.json (version 1, counts only), and the genomic counts by grain
# (release, batch, group, chromosome, annotation) written next to qa.json as genomic-<grain>.csv. Nothing here prints or stores a patient, sample or
# subject id: only counts, names of groups, genes, chromosomes and annotation values.

GENE = "Gene_with_variant"
ANNOTATIONS = ("Variant_severity", "Variant_class", "Variant_frequency_as_text")
EXPECT_VERSION = 1
NO_EXPECT = "no expectations file"
GENOMIC_BUDGET = 300.0  # seconds a gating genomic query may take
GRAIN_BUDGET = 120.0  # seconds a non-gating one may take
SCAN_BUDGET = 1800.0  # seconds all the non-gating queries of a run may take together: what is left when it is spent is SKIP
MIN_GROUP = 50  # a group whose index lists fewer patients is not failed for showing none
MAX_VALUES = 20  # values of one annotation column that are counted per gene
MAX_OVER = 3  # non-gating queries over their budget after which the rest of the scan is not asked
PANEL_DIR = os.path.join(HERE, "fixtures")
GRAINS = {  # grain -> the columns of genomic-<grain>.csv
    "release": ["metric", "value", "note"],
    "batch": ["batch", "groups", "patients_expected", "objects_expected", "bytes_expected", "folder_found", "chromosome_folders", "objects_found", "bytes_found", "status", "note"],
    "group": ["group", "batch", "index_samples", "index_patients", "left_out_samples", "visible_patients", "status", "note"],
    "chromosome": ["chromosome", "gene", "batches_with_chromosome", "patients", "variants", "seconds", "status", "note"],
    "annotation": ["chromosome", "gene", "column", "value", "patients", "variants", "seconds", "status", "note"],
}


def is_count(v):
    return isinstance(v, int) and not isinstance(v, bool) and v >= 0


def is_names(v):
    return isinstance(v, list) and all(isinstance(x, str) for x in v)


def read_expect(path):
    """(expectation dict, None) of a genomic-expected.json, or (None, why) when it cannot be read or is not version 1 of the shape (counts only). Every
    part that the checks read is validated, so a malformed file is a reason and not a crash. The chromosomes are normalised (`chr1` and `1` agree)."""
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
    except (OSError, ValueError) as e:
        return None, f"cannot read {path}: {e}"
    name = os.path.basename(path)
    if not isinstance(data, dict) or data.get("version") != EXPECT_VERSION:
        return None, f"{name} is not version {EXPECT_VERSION}"
    bad = [k for k in ("chromosomes", "info_columns") if not is_names(data.get(k))]
    bad += [k for k in ("batches", "groups") if not isinstance(data.get(k), dict) or not data.get(k)]
    bad += [k for k in ("cross_partition_patients_index", "patients_sum") if not is_count(data.get(k))]
    if isinstance(data.get("batches"), dict):
        for b, e in data["batches"].items():
            if not (isinstance(e, dict) and is_names(e.get("groups")) and is_count(e.get("patients")) and all(e.get(k) is None or is_count(e.get(k)) for k in ("objects", "bytes"))):
                bad.append(f"batches.{b}")
    if isinstance(data.get("groups"), dict):
        for g, e in data["groups"].items():
            if not (isinstance(e, dict) and isinstance(e.get("batch"), str) and all(is_count(e.get(k)) for k in ("index_samples", "index_patients", "left_out_samples"))):
                bad.append(f"groups.{g}")
    if bad:
        return None, f"{name} has no usable " + ", ".join(bad[:5]) + (f" (and {len(bad) - 5} more)" if len(bad) > 5 else "")
    return dict(data, chromosomes=sorted({genomic.chromosome_name(c) for c in data["chromosomes"]})), None


def read_tsv(path):
    with open(path, encoding="utf-8") as f:
        return [[c.strip() for c in ln.rstrip("\r\n").split("\t")] for ln in f if ln.strip() and not ln.startswith("#")]


def read_presence_panel(path):
    """The genes of a presence panel: a TSV with the gene in its first column (an optional `gene` header line and further columns are ignored)."""
    rows = read_tsv(path)
    return sorted({r[0] for r in rows if r[0] and r[0].lower() != "gene"})


def read_chromosome_panel(path):
    """[(chromosome, gene)] of a chromosome panel: a TSV with the chromosome and the gene in its first two columns (an optional `chromosome` header line is ignored)."""
    pairs = {(genomic.chromosome_name(r[0]), r[1]) for r in read_tsv(path) if len(r) >= 2 and r[0] and r[1] and r[0].lower() != "chromosome"}
    order = {c: i for i, c in enumerate(genomic.natural({c for c, _ in pairs}))}
    return sorted(pairs, key=lambda e: (order[e[0]], e[1]))


class Answer:
    """One genomic query: what came back, how long it took and the budget it had."""

    def __init__(self, code, text, seconds, budget):
        self.code, self.text, self.seconds, self.budget = code, text or "", seconds, budget

    @property
    def over(self):
        return self.seconds > self.budget or (self.code is None and "timed out" in self.text.lower())

    @property
    def service_error(self):
        return self.code is not None and self.code >= 500

    def count(self):
        """The count of a COUNT answer (HTTP 200 and an integer body), else None: an error status with a numeric body is not a count."""
        try:
            return int(self.text.strip()) if self.code == 200 else None
        except ValueError:
            return None

    def json(self):
        try:
            return json.loads(self.text) if self.code == 200 else None
        except ValueError:
            return None

    def why(self):
        if self.code is None:
            return f"no answer: {self.text[:80]}"
        return f"HTTP {self.code}, no usable answer (body {len(self.text.strip())} bytes)"


def timed(client, budget, consents, clause=None, result="COUNT", genomic_filters=None):
    t0 = time.monotonic()
    code, text = client.query(consents, clause, result, genomic_filters=genomic_filters, timeout=budget)
    return Answer(code, text, time.monotonic() - t0, budget)


def outcome(gating, ans, value, ok=True):
    """(status, detail) of one genomic query. Over its time budget: INCONCLUSIVE for a gating query (a slow release is not a failed one, and not a
    pass), SKIP otherwise. No usable value: FAIL for a gating query (the service answered wrongly), SKIP for a non-gating one ("service error" for an
    HTTP 5xx). A usable value: PASS, or FAIL when a gating query's value is not `ok`. A non-gating row is never INCONCLUSIVE and never FAIL."""
    if ans.over:
        return (INCONCLUSIVE if gating else SKIP), f"over its time budget of {ans.budget:g} s (took {ans.seconds:.1f} s)" + (": not a verdict" if gating else "")
    if value is None:
        if gating:
            return FAIL, ans.why()
        return SKIP, (f"service error (HTTP {ans.code})" if ans.service_error else ans.why())
    return (PASS if ok or not gating else FAIL), ""


def variant_count(ans):
    """The `count` of a VARIANT_COUNT_FOR_QUERY answer, or None."""
    data = ans.json()
    value = data.get("count") if isinstance(data, dict) else None
    if isinstance(value, str) and value.isdigit():
        value = int(value)
    return value if is_count(value) else None


def gene_filter(genes):
    return [{"key": GENE, "values": sorted(genes)}]


def log_counts(text):
    """(patients loaded, duplicates logged or None) from the HPDS log: the last `N patient ids loaded from patient partitions` line and the last
    `N duplicate patients found in patient partitions` line before it (HPDS logs that only when there are duplicates)."""
    loaded = list(re.finditer(r"(\d+) patient ids loaded from patient partitions", text))
    if not loaded:
        return None, None
    start = loaded[-2].end() if len(loaded) > 1 else 0  # a log kept over a restart: the duplicate line belongs to the last load only
    dups = [int(m.group(1)) for m in re.finditer(r"(\d+) duplicate patients found in patient partitions", text) if start <= m.start() < loaded[-1].start()]
    return int(loaded[-1].group(1)), (dups[-1] if dups else None)


def check_genomic_load(rep, args, expect, logs):
    """The patient lines of the whole HPDS log: loaded + duplicates = the batches' patients added up, the duplicates are at most the patients the
    index has in more than one batch, and a log with no duplicate line means none (HPDS logs the line only above 0, so a line saying 0 is wrong)."""
    check = "genomic.load"
    text = logs(args.hpds_container) if getattr(args, "hpds_container", None) else None
    if text is None:
        rep.add(check, "log", INCONCLUSIVE, "the HPDS log cannot be read, so the genomic patient count is not known")
        return None
    loaded, dups = log_counts(text)
    if loaded is None:
        rep.add(check, "log", FAIL, "the log has no 'patient ids loaded from patient partitions' line: no genomic processor started")
        return None
    n = dups or 0
    if expect is None:  # measured only: the log's counts are kept, the comparisons with the index are not made
        rep.add(check, "patients loaded", PASS if loaded > 0 else FAIL,
                f"{loaded} patient ids loaded, {n} duplicate(s) logged" if loaded > 0 else "the log says 0 patient ids loaded: no genomic data is served", "> 0", loaded)
        rep.add(check, genomic.CASE_LOADED, SKIP, NO_EXPECT)
        rep.add(check, genomic.CASE_DUPLICATES, SKIP, NO_EXPECT)
    else:
        rep.eq(check, genomic.CASE_LOADED, expect["patients_sum"], loaded + n)
        cross = expect["cross_partition_patients_index"]
        rep.add(check, genomic.CASE_DUPLICATES, PASS if n <= cross else FAIL, "" if n <= cross else f"{n} duplicate patients logged, the index has {cross} in more than one batch",
                f"<= {cross}", n)
    rep.add(check, "duplicate line", FAIL if dups == 0 else PASS,
            "the log says 0 duplicate patients, a line HPDS writes only above 0" if dups == 0 else "no duplicate line: none" if dups is None else f"{dups} duplicate patients logged")
    return loaded, n


def check_genomic_columns(rep, hpds, consents, expect, budget):
    """INFO_COLUMN_LISTING names exactly the info columns of the release (a column that several batches list is one column). Without expectations the
    columns returned are counted and not compared. Returns the number of columns listed (None when the HPDS did not answer)."""
    check = "genomic.columns"
    ans = timed(hpds, budget, consents, None, "INFO_COLUMN_LISTING")
    data = ans.json()
    keys = {c["key"] for c in data if isinstance(c, dict) and isinstance(c.get("key"), str)} if isinstance(data, list) else None
    status, why = outcome(True, ans, keys)
    if keys is None or status != PASS:
        rep.add(check, "INFO_COLUMN_LISTING", status, why, len(expect["info_columns"]) if expect else None, None, ans.seconds)
        return None
    if expect is None:
        rep.add(check, "INFO_COLUMN_LISTING", PASS, f"{len(keys)} column(s) returned", None, len(keys), ans.seconds)
        rep.add(check, "info_columns diff", SKIP, NO_EXPECT)
        return len(keys)
    want = set(expect["info_columns"])
    missing, extra = sorted(want - keys), sorted(keys - want)
    detail = "; ".join(x for x in (f"missing {len(missing)}: {', '.join(missing[:MAX_SHOWN])}" if missing else "", f"unexpected {len(extra)}: {', '.join(extra[:MAX_SHOWN])}" if extra else "") if x)
    rep.add(check, "INFO_COLUMN_LISTING", FAIL if detail else PASS, detail, len(want), len(keys), ans.seconds)
    return len(keys)


def check_genomic_presence(rep, hpds, consents, presence, budget):
    """A bounded genomic filter (the union of the presence panel's genes) counts patients: above 0, or the release has no variants to find.
    Returns the count (None when it was not answered)."""
    check = "genomic.presence"
    ans = timed(hpds, budget, consents, None, "COUNT", gene_filter(presence))
    n = ans.count()
    status, why = outcome(True, ans, n, n is not None and n > 0)
    if status == FAIL and n == 0:
        why = f"no patient has a variant in the {len(presence)} panel gene(s)"
    rep.add(check, f"{len(presence)} gene(s) of the presence panel", status, why, "> 0", n, ans.seconds)
    return n


def check_genomic_groups(rep, hpds, consents, expect, presence, budget, min_group, groups=None):
    """The consent groups of the release as the phenotype side sees them: the CATEGORICAL_CROSS_COUNT of `\\_consents\\` (the groups named as its values,
    so a group with no patient is answered with 0) under the presence filter, asked for every study partition and the global one. Per group:
    FAIL when no patient is visible although its index lists at least `min_group`; visible above the index is a finding (the count is given: a
    patient of the group that another batch loaded), the shortfall (index - left out - visible) is information; a group that is not a value of
    `\\_consents\\` is SKIP (its name is not in the phenotype data). Visible patients are those in both the genomic data and the phenotype data.
    Without expectations (`expect` None) the groups are the given list (None or empty: SKIP, no group list), each is counted and its row has no
    expected cells, and the bounds are one SKIP row; a list that names no value of `\\_consents\\` is INCONCLUSIVE, as with expectations."""
    check = "genomic.groups"
    measured = expect is None
    if measured:
        groups = sorted(set(groups or []))
        if not groups:
            rep.add(check, "groups", SKIP, "no group list (--genomic-groups is not given and the store has no study partitions)")
            return
    else:
        groups = sorted(expect["groups"])
        if not groups:
            rep.add(check, "groups", INCONCLUSIVE, "the expectations list no group")
            return
    blank = {"batch": "", "index_samples": "", "index_patients": "", "left_out_samples": ""}
    clause = compare.values_filter(pheno.CONSENTS_PATH, groups)
    ans = timed(hpds, budget, consents, clause, "CATEGORICAL_CROSS_COUNT", gene_filter(presence))
    data = ans.json()
    counts = data.get(pheno.CONSENTS_PATH) if isinstance(data, dict) else None
    counts = counts if isinstance(counts, dict) else None
    status, why = outcome(True, ans, counts)
    if status == PASS:  # an answer that names no expected group says nothing about them: not a pass, not a failure
        matched = sum(1 for g in groups if is_count(counts.get(g)))
        if matched == 0:
            status = INCONCLUSIVE
            why = (f"no {'listed' if measured else 'expected'} group is a value of {pheno.CONSENTS_PATH} in the answer ({len(counts)} value(s) returned, "
                   f"{len(groups)} group(s) {'listed' if measured else 'expected'}): the groups could not be looked at")
    elif counts is None and not ans.over and ans.json() is not None:
        status, why = INCONCLUSIVE, f"the answer has no {pheno.CONSENTS_PATH} map (HTTP {ans.code}): the groups could not be looked at"
    if status != PASS:
        rep.add(check, "CATEGORICAL_CROSS_COUNT", status, why, len(groups), None, ans.seconds)
        for g in groups:
            e = blank if measured else expect["groups"][g]
            rep.grain("group", group=g, batch=e["batch"], index_samples=e["index_samples"], index_patients=e["index_patients"], left_out_samples=e["left_out_samples"],
                      visible_patients="", status=status, note=why)
        return
    for g in groups:
        e = blank if measured else expect["groups"][g]
        index, left = e["index_patients"], e["left_out_samples"]
        row = {"group": g, "batch": e["batch"], "index_samples": e["index_samples"], "index_patients": index, "left_out_samples": left}
        if g not in counts or not is_count(counts[g]):
            note = f"the group is not a value of {pheno.CONSENTS_PATH} in the phenotype data"
            rep.add(check, g, SKIP, note, None if measured else index, None, ans.seconds)
            rep.grain("group", **row, visible_patients="", status=SKIP, note=note)
            continue
        visible = counts[g]
        note = ""
        if measured:
            st = PASS
        elif visible == 0 and index >= min_group:
            st, note = FAIL, f"no patient is visible: the index lists {index} (at least {min_group})"
        elif visible == 0:
            st, note = PASS, f"info: no patient visible, the index lists {index} (under {min_group}, not failed)"
        elif visible > index:
            st, note = PASS, f"finding: {visible} patients visible, {visible - index} more than the {index} the index lists"
        else:
            st = PASS
            short = index - left - visible
            note = f"info: {short} patients of the index are not visible (index {index} - left out {left} - visible {visible})" if short > 0 else ""
        rep.add(check, g, st, note, None if measured else index, visible, ans.seconds)
        rep.grain("group", **row, visible_patients=visible, status=st, note=note)
    if measured:
        rep.add(check, "group bounds", SKIP, NO_EXPECT)


def check_genomic_open(rep, opn, presence, budget):
    """The open HPDS runs no genomic processor: a genomic filter must not be answered with a count (its answer is an error)."""
    check = "genomic.open"
    if opn is None:
        rep.add(check, "open HPDS", SKIP, "no open-mode HPDS (--open)")
        return
    ans = timed(opn, budget, [], None, "COUNT", gene_filter(presence))
    n = ans.count()
    if ans.over:
        rep.add(check, "genomic filter", INCONCLUSIVE, outcome(True, ans, n)[1], "no count", None, ans.seconds)
    elif ans.code is None:
        rep.add(check, "genomic filter", INCONCLUSIVE, ans.why(), "no count", None, ans.seconds)
    elif n is not None:
        rep.add(check, "genomic filter", FAIL, f"the open HPDS answered a count ({n}) for a genomic filter", "no count", n, ans.seconds)
    else:
        rep.add(check, "genomic filter", PASS, f"HTTP {ans.code}, no count", "no count", None, ans.seconds)


def scan_batches(path):
    """{folder: {"chromosomes": [names], "objects": n, "bytes": n}} for the folders under the genomic directory: file counts and sizes, nothing read."""
    out = {}
    if not path or not os.path.isdir(path):
        return out
    for batch in genomic.subdirs(path):
        objects = size = 0
        for root, _dirs, files in os.walk(os.path.join(path, batch)):
            objects += len(files)
            for f in files:
                try:  # HPDS writes and renames cache files while the folder is walked
                    size += os.path.getsize(os.path.join(root, f))
                except OSError:
                    objects -= 1
        out[batch] = {"chromosomes": genomic.natural({genomic.chromosome_name(c) for c in genomic.subdirs(os.path.join(path, batch))}), "objects": objects, "bytes": size}
    return out


def grain_batches(rep, expect, found):
    """One row per batch of the expectations (and per folder that is not in them): the expected patients, objects and bytes next to the folder's
    chromosome folders, files and size (the files of a served folder include the caches HPDS wrote, so objects and bytes are shown, not judged)."""
    check = "genomic.batch"
    measured = expect is None  # no expectations file: the folders found are listed, nothing is compared with them
    want_chromosomes = set() if measured else set(expect["chromosomes"])
    expected = {} if measured else expect["batches"]
    for b in sorted(set(expected) | set(found)):
        e, f = expected.get(b), found.get(b)
        row = {"batch": b, "groups": len(e["groups"]) if e else "", "patients_expected": e["patients"] if e else "", "objects_expected": "" if not e or e.get("objects") is None else e["objects"],
               "bytes_expected": "" if not e or e.get("bytes") is None else e["bytes"], "folder_found": "yes" if f else "no",
               "chromosome_folders": len(f["chromosomes"]) if f else "", "objects_found": f["objects"] if f else "", "bytes_found": f["bytes"] if f else ""}
        if not f:
            note, status = "the folder is not in the genomic directory", SKIP
        elif measured:
            note, status = "", PASS
        elif not e:
            note, status = "the folder is not in the expectations", SKIP
        else:
            missing = sorted(want_chromosomes - set(f["chromosomes"]))
            note, status = (f"no folder for {len(missing)} chromosome(s): {', '.join(genomic.natural(missing)[:MAX_SHOWN])}" if missing else ""), PASS
        rep.add(check, b, status, note or f"{row['chromosome_folders']} chromosome folder(s), {row['objects_found']} file(s)")
        if e and (e.get("objects") is None or e.get("bytes") is None):
            rep.add(check, f"{b} objects and bytes", SKIP, "the expectations carry no objects and bytes for this batch (written without a listing)")
        rep.grain("batch", **row, status=status, note=note)


class Scan:
    """The non-gating queries (chromosome and annotation grains, full scan): each has its own time budget and records its time, and once MAX_OVER
    of them ran over it the rest are not asked (they would only wait). Never INCONCLUSIVE: PASS, or SKIP with the reason."""

    def __init__(self, hpds, consents, budget, total=SCAN_BUDGET):
        self.hpds, self.consents, self.budget, self.over, self.total = hpds, consents, budget, 0, total
        self.started = time.monotonic()

    def spent(self):
        """Why the scan stops, or None: its total time budget is used up, or MAX_OVER queries ran over their own."""
        if time.monotonic() - self.started > self.total:
            return f"not asked: the time budget of {self.total:g} s for the non-gating queries is spent"
        if self.over >= MAX_OVER:
            return f"not asked: {self.over} earlier queries ran over their time budget"
        return None

    def counts(self, filters):
        """{"patients", "variants", "seconds", "status", "note"}: the patients of a COUNT and the variants of a VARIANT_COUNT_FOR_QUERY for the same filters."""
        why = self.spent()
        if why:
            return {"patients": None, "variants": None, "seconds": 0.0, "status": SKIP, "note": why}
        pa = timed(self.hpds, self.budget, self.consents, None, "COUNT", filters)
        patients, notes, variants, seconds = pa.count(), [], None, pa.seconds
        status, why = outcome(False, pa, patients)
        if status != PASS:
            notes.append(f"patients: {why}")
        if pa.over:  # the variants of a query whose patients took that long would only wait as long
            notes.append("variants: not asked")
            self.over += 1
        else:
            va = timed(self.hpds, self.budget, self.consents, None, "VARIANT_COUNT_FOR_QUERY", filters)
            variants, seconds = variant_count(va), seconds + va.seconds
            status, why = outcome(False, va, variants)
            if status != PASS:
                notes.append(f"variants: {why}")
            self.over += va.over
        return {"patients": patients, "variants": variants, "seconds": seconds, "status": SKIP if notes else PASS, "note": "; ".join(notes)}


def put(rep, check, case, grain, row, r):
    """The row of a non-gating count in qa.json and in its grain's CSV."""
    detail = r["note"] or f"patients {r['patients']}, variants {r['variants']}"
    rep.add(check, case, r["status"], detail, None, r["patients"], r["seconds"])
    rep.grain(grain, **row, patients="" if r["patients"] is None else r["patients"], variants="" if r["variants"] is None else r["variants"],
              seconds=round(r["seconds"], 2), status=r["status"], note=r["note"])


def grain_chromosomes(rep, scan, panel, found):
    """Per chromosome-panel gene: the patients with a variant in it and its variants."""
    for chromosome, gene in panel:
        r = scan.counts(gene_filter([gene]))
        have = sum(1 for f in found.values() if chromosome in f["chromosomes"])
        put(rep, "genomic.chromosome", f"{chromosome} {gene}", "chromosome", {"chromosome": chromosome, "gene": gene, "batches_with_chromosome": have if found else ""}, r)


def annotation_values(hpds, column, budget):
    """(values, truncated, None) of an annotation column, or (None, False, why): the first MAX_VALUES values the HPDS lists for it."""
    t0 = time.monotonic()
    code, text = hpds.get("/PIC-SURE/v3/search/values/?" + urllib.parse.urlencode({"genomicConceptPath": column, "query": "", "page": 1, "size": MAX_VALUES + 1}), budget)
    ans = Answer(code, text, time.monotonic() - t0, budget)
    try:
        values = sorted(v for v in json.loads(text)["results"] if isinstance(v, str)) if code == 200 else None
    except (ValueError, KeyError, TypeError):
        values = None
    status, why = outcome(False, ans, values)
    return (values[:MAX_VALUES], len(values) > MAX_VALUES, None) if status == PASS else (None, False, why)


def grain_annotations(rep, scan, hpds, panel, budget):
    """Per chromosome-panel gene and per value of Variant_severity, Variant_class and Variant_frequency_as_text: patients and variants."""
    for column in ANNOTATIONS:
        if scan.spent():
            rep.add("genomic.annotation", column, SKIP, scan.spent())
            continue
        values, truncated, why = annotation_values(hpds, column, budget)
        if values is None:
            rep.add("genomic.annotation", column, SKIP, f"the values of {column} are not listed: {why}")
            continue
        if truncated:
            rep.add("genomic.annotation", column, PASS, f"the first {MAX_VALUES} values are counted")
        for chromosome, gene in panel:
            for value in values:
                r = scan.counts(gene_filter([gene]) + [{"key": column, "values": [value]}])
                put(rep, "genomic.annotation", f"{chromosome} {gene} {column}={value}", "annotation",
                    {"chromosome": chromosome, "gene": gene, "column": column, "value": value}, r)


def full_scan(rep, scan, hpds, presence, budget):
    """The optional full scan (--genomic-full-scan): the release as a whole, with no gene to narrow it. Patients and variants for every value of each
    annotation column (the chromosome `all`, the gene `*`), for each gene of the presence panel alone (the chromosome `panel`), and for any annotated
    variant (every severity value). Non-gating, like the other grains."""
    check = "genomic.fullscan"
    severity = None
    for column in ANNOTATIONS:
        if scan.spent():
            rep.add(check, column, SKIP, scan.spent())
            continue
        values, _truncated, why = annotation_values(hpds, column, budget)
        if values is None:
            rep.add(check, column, SKIP, f"the values of {column} are not listed: {why}")
            continue
        if column == ANNOTATIONS[0]:
            severity = values
        for value in values:
            r = scan.counts([{"key": column, "values": [value]}])
            put(rep, check, f"{column}={value}", "annotation", {"chromosome": "all", "gene": "*", "column": column, "value": value}, r)
    for gene in presence:
        put(rep, check, f"panel gene {gene}", "chromosome", {"chromosome": "panel", "gene": gene, "batches_with_chromosome": ""}, scan.counts(gene_filter([gene])))
    if severity:
        r = scan.counts([{"key": ANNOTATIONS[0], "values": severity}])
        detail = r["note"] or f"patients {r['patients']}, variants {r['variants']}"
        rep.add(check, "any annotated variant", r["status"], detail, None, r["patients"], r["seconds"])
        rep.grain("release", metric="patients_with_any_annotated_variant", value="" if r["patients"] is None else r["patients"], note=r["note"])
        rep.grain("release", metric="variants_any_annotated", value="" if r["variants"] is None else r["variants"], note=r["note"])
    else:
        rep.add(check, "any annotated variant", SKIP, scan.spent() or "the values of Variant_severity are not listed")


def check_genomic_release(rep, hpds, opn, consents, expect, args, logs, manifest=None, groups=None, groups_unreadable=False):
    """The checks of a run with --genomic-expect: the four gates on the HPDS (load, columns, presence, groups), the open HPDS, and the counts by grain.
    With `expect` None (no expectations file) every query is still asked and counted; the comparisons that need expectations are SKIP rows, and
    `groups` is the list of consent groups to count (None: no list); `groups_unreadable`: the list file could not be read (its INCONCLUSIVE row
    is already in the report) and the groups cross count is not asked."""
    budget, grain_budget = args.genomic_budget, args.genomic_grain_budget
    panel_error = None
    try:
        presence = read_presence_panel(args.genomic_panel_presence or os.path.join(PANEL_DIR, "genomic-panel-presence.tsv"))
        chromosomes = read_chromosome_panel(args.genomic_panel_chromosomes or os.path.join(PANEL_DIR, "genomic-panel-chromosomes.tsv"))
    except OSError as e:
        presence = chromosomes = None
        panel_error = f"cannot read a gene panel: {e}"
    if panel_error is None and not presence:
        panel_error = "the presence panel has no gene"
    found = scan_batches(args.genomic_dir)
    rows = rep.grains["release"]
    if expect is None:
        rows += [{"metric": m, "value": "", "note": NO_EXPECT} for m in ("release", "batches_expected", "groups_expected", "chromosomes_expected", "info_columns_expected",
                                                                           "patients_sum_expected", "cross_partition_patients_index_expected")]
    else:
        for metric, value, note in (("release", expect.get("release", ""), ""), ("batches_expected", len(expect["batches"]), ""), ("groups_expected", len(expect["groups"]), ""),
                                    ("chromosomes_expected", len(expect["chromosomes"]), ""), ("info_columns_expected", len(expect["info_columns"]), ""),
                                    ("patients_sum_expected", expect["patients_sum"], "the batches' patients added up"),
                                    ("cross_partition_patients_index_expected", expect["cross_partition_patients_index"], "over the patients, the batches holding them minus one")):
            rows.append({"metric": metric, "value": value, "note": note})
    loaded = check_genomic_load(rep, args, expect, logs)
    if loaded:
        rows += [{"metric": "genomic_patients_loaded", "value": loaded[0], "note": "distinct patients HPDS loaded (each patient once, orphans included)"},
                 {"metric": "genomic_duplicates_logged", "value": loaded[1], "note": "patients loaded into more than one batch"}]
    columns = check_genomic_columns(rep, hpds, consents, expect, budget)
    if expect is None:
        rows.append({"metric": "info_columns_returned", "value": "" if columns is None else columns, "note": "columns the HPDS listed"})
    if panel_error:
        for check in ("genomic.presence", "genomic.groups"):
            rep.add(check, "panel", INCONCLUSIVE, panel_error)
    else:
        n = check_genomic_presence(rep, hpds, consents, presence, budget)
        rows.append({"metric": "patients_with_presence_panel_variant", "value": "" if n is None else n, "note": "in the genomic and the phenotype data, any consent"})
        if n == 0:
            rep.add("genomic.groups", "groups", SKIP, "no patient has a presence-panel variant (genomic.presence): the groups are not asked")
        elif groups_unreadable:
            pass  # the INCONCLUSIVE row of the unreadable group list is in the report: the groups are not asked
        else:
            check_genomic_groups(rep, hpds, consents, expect, presence, budget, args.genomic_min_group, groups)
    if getattr(args, "genomic_only", False):
        rep.add("genomic.open", "open HPDS", SKIP, "not run: genomic only")
    elif panel_error:
        rep.add("genomic.open", "genomic filter", INCONCLUSIVE, panel_error)
    else:
        check_genomic_open(rep, opn, presence, budget)
    orphans = manifest.get("orphans") if manifest else None
    if is_count(orphans):
        rep.add("genomic.release", genomic.CASE_NOT_IN_PHENO, PASS, "patients of the genomic data that are in no partition of the phenotype data", None, orphans)
        rows.append({"metric": "genomic_patients_not_in_pheno", "value": orphans, "note": "from the fixture's manifest"})
    else:
        why = "the number is known only for the fixture (its manifest lists the patients of the phenotype data); counts cannot tell them from the others"
        rep.add("genomic.release", genomic.CASE_NOT_IN_PHENO, SKIP, why)
        rows.append({"metric": "genomic_patients_not_in_pheno", "value": "", "note": why})
    grain_batches(rep, expect, found)
    if expect is None:
        rows.append({"metric": "batches_found", "value": len(found), "note": "folders under the genomic directory"})
        rep.add("genomic.batch", "expected patients, objects and bytes", SKIP, NO_EXPECT)
        rep.add("genomic.batch", "chromosome-folder set", SKIP, NO_EXPECT)
    scan = Scan(hpds, consents, grain_budget, args.genomic_scan_budget)
    if panel_error:
        rep.add("genomic.chromosome", "panel", SKIP, panel_error)
        rep.add("genomic.annotation", "panel", SKIP, panel_error)
    else:
        grain_chromosomes(rep, scan, chromosomes, found)
        grain_annotations(rep, scan, hpds, chromosomes, grain_budget)
        if args.genomic_full_scan:
            full_scan(rep, scan, hpds, presence, grain_budget)


def skip_fixture_checks(rep, measured=False):
    """With --genomic-expect (or measure-only) the checks that need the fixture's patient ids are not run: one SKIP row each, with the reason."""
    why = ("a real release is measured only: the fixture's ids and expected answers (genomic.json) are not used" if measured
           else "a real release is checked against genomic-expected.json: the fixture's ids and expected answers (genomic.json) are not used")
    for check in ("genomic.patients", "genomic.variant_spec", "genomic.info", "genomic.combined", "genomic.consent"):
        rep.add(check, "fixture", SKIP, why)


# ----------------------------------------------------------------------------------------------------------------------------


def write_reports(rep, summary, out_dir):
    os.makedirs(out_dir, exist_ok=True)
    with open(os.path.join(out_dir, "qa.json"), "w", encoding="utf-8") as f:
        json.dump({"summary": summary, "results": rep.results}, f, indent=1, sort_keys=True)
        f.write("\n")
    with open(os.path.join(out_dir, "qa.tsv"), "w", encoding="utf-8") as f:
        f.write("status\tcheck\tcase\texpected\tgot\tdetail\n")
        for r in rep.results:
            cells = [r["status"], r["check"], r["case"], r["expected"], r["got"], r["detail"]]
            f.write("\t".join(str(x).replace("\t", " ").replace("\n", " ") if x is not None else "" for x in cells) + "\n")
    for grain, rows in (rep.grains or {}).items():  # genomic counts by grain: header always, so a run that asked nothing still leaves the files
        with open(os.path.join(out_dir, f"genomic-{grain}.csv"), "w", encoding="utf-8", newline="") as f:
            w = csv.DictWriter(f, fieldnames=GRAINS[grain], lineterminator="\n")
            w.writeheader()
            w.writerows(rows)


def print_summary(rep, out_dir, verbose):
    by = {}
    for r in rep.results:
        by.setdefault(r["check"], {PASS: 0, FAIL: 0, INCONCLUSIVE: 0, SKIP: 0})[r["status"]] += 1
    for check in sorted(by):
        c = by[check]
        verdict = FAIL if c[FAIL] else INCONCLUSIVE if c[INCONCLUSIVE] else PASS if c[PASS] else SKIP
        print(f"{verdict:12} {check:24} pass {c[PASS]}, fail {c[FAIL]}, inconclusive {c[INCONCLUSIVE]}, skip {c[SKIP]}")
    for r in rep.results:
        if r["check"] == "stigvar.open" and r["case"] == "coverage":
            print(f"  stigvar coverage: {r['detail']}")
    for ds, h in sorted(rep.harmonized.items()):
        print(f"  harmonized coverage ({ds}): {h['studies']} studies, {h['paths']} paths; {len(h['none'])} hold none" + (f": {', '.join(h['none'])}" if h["none"] else ""))
    for status in (FAIL, INCONCLUSIVE):
        shown = [r for r in rep.results if r["status"] == status]
        for r in shown[: (len(shown) if verbose else MAX_SHOWN * 4)]:
            print(f"  {status} {r['check']} {r['case']}: {r['detail']}")
        if len(shown) > MAX_SHOWN * 4 and not verbose:
            print(f"  ... {len(shown) - MAX_SHOWN * 4} more {status} in {out_dir}/qa.tsv")


def read_genomic_manifest(path):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError, TypeError):
        return None


def read_groups_file(path):
    """(groups, None) of a --genomic-groups file: one consent group per line, blank lines and `#` comments ignored; (None, why) when it cannot be read or lists no group."""
    try:
        with open(path, encoding="utf-8") as f:
            lines = [ln.split("#", 1)[0].strip() for ln in f]
    except (OSError, UnicodeError) as e:
        return None, f"cannot read --genomic-groups {path}: {e}"
    groups = sorted({ln for ln in lines if ln})
    return (groups, None) if groups else (None, f"--genomic-groups {path} lists no group")


def store_partitions(store):
    """(study partitions, global partitions) named by a partitioned store directory, as the release gate names them (every subdirectory; the global
    partitions are those named `global` or `_global`); ([], []) for a directory that is one unpartitioned HPDS dataset (it holds
    allObservationsStore.javabin itself) and for a missing one."""
    if not store or not os.path.isdir(store) or os.path.isfile(os.path.join(store, "allObservationsStore.javabin")):
        return [], []
    names = [n for n in sorted(os.listdir(store)) if os.path.isdir(os.path.join(store, n))]
    glob = [n for n in names if n in GLOBAL_NAMES]
    return [n for n in names if n not in glob], glob


def release_consents(all_parts, glob):
    """The consents that authorize every genomic query of a release: every study partition and the global partition (`_global` when the store has none).
    The release gate and --genomic-only both compose them here, so the counts of the two agree."""
    return list(all_parts) + (list(glob) or [pheno.GLOBAL_PARTITION])


def store_consents(store, hpds=None):
    """(consents, source, None) of the store's consents, or (None, None, why). A partitioned store: every study partition and the global partition.
    One unpartitioned dataset directory (allObservationsStore.javabin): every value of the `\\_consents\\` concept in its columnMeta.csv (categoryValues);
    with no columnMeta.csv (only the binary columnMeta.javabin, which is not read) the values are asked of the HPDS being tested, a search for the
    concept (`hpds`, a Client that is up)."""
    if not store or not os.path.isdir(store):
        return None, None, f"--store {store} is not a directory"
    if os.path.isfile(os.path.join(store, "allObservationsStore.javabin")):
        path = os.path.join(store, "columnMeta.csv")
        if not os.path.isfile(path):
            if hpds is None:
                return None, None, f"{store} is one unpartitioned dataset with no columnMeta.csv: the values of {pheno.CONSENTS_PATH} cannot be read"
            values, why = hpds.category_values(pheno.CONSENTS_PATH)
            if values is None:
                return None, None, (f"{store} is one unpartitioned dataset with no columnMeta.csv and the HPDS search does not give the values of "
                                    f"{pheno.CONSENTS_PATH}: {why}")
            return values, f"{len(values)} from HPDS search {pheno.CONSENTS_PATH} values", None
        concept = pheno.parse_column_meta(path).get(pheno.CONSENTS_PATH)
        values = sorted(set(concept["values"])) if concept else []
        if not values:
            return None, None, f"the columnMeta.csv of {store} has no values of {pheno.CONSENTS_PATH}: the consents that authorize the genomic queries are unknown"
        return values, f"{len(values)} from store columnMeta.csv {pheno.CONSENTS_PATH} values", None
    studies, glob = store_partitions(store)
    if not studies:
        return None, None, f"no study partitions under {store}: the consents that authorize the genomic queries are unknown"
    consents = release_consents(studies, glob)
    return consents, f"{len(studies)} study partition(s) + global ({', '.join(glob) or pheno.GLOBAL_PARTITION})", None


def run_genomic_only(rep, args, hpds, expect, measured, groups, groups_unreadable, manifest, logs, t0):
    """--genomic-only: the genomic checks and nothing else. The phenotype, union, global, studies-consents, open, stigvar, api and dict checks are one
    "not run" row (never a failure), and the global-layout rules do not apply: --store (required) may be one unpartitioned dataset.
    The consents sent with every genomic query come from the store (store_consents), never from the group list. The groups are the list of
    --genomic-groups, else the groups of the expectations, else the study partitions of a partitioned store; they only name the groups of the
    groups cross count."""
    rep.add("layers", "not run", SKIP, "not run: genomic only (phenotype, union, global, studies-consents, open, stigvar, api and dict checks)")
    consents, source, why = store_consents(args.store, hpds)
    if consents is None:
        rep.add("setup", "consents", INCONCLUSIVE, why)
        return rep, {"genomic_only": True, "setup": "no consents", "seconds": round(time.time() - t0, 1)}
    rep.add("genomic.consents", "consents", PASS, f"consents: {source}", None, len(consents))
    studies, _ = store_partitions(args.store)
    if expect:
        groups = sorted(expect["groups"])
    elif groups is None and not args.genomic_groups:
        groups = studies or None
    if expect or measured:
        check_genomic_release(rep, hpds, None, consents, expect, args, logs, manifest, groups, groups_unreadable)
    return rep, {"genomic_only": True, "groups": len(groups or []), "consents": f"{source}", "consents_count": len(consents), "seconds": round(time.time() - t0, 1)}


def run(args, inspect=services_ref.inspect_container, env_inspect=compare.docker_inspect_env, logs=container_logs, state=container_state):
    t0 = time.time()
    rep = Report()
    measured = measure_only(args)
    if getattr(args, "genomic_expect", None) or measured:
        rep.grains = {g: [] for g in GRAINS}
    rng = random.Random(args.seed)
    hpds = Client(args.hpds)
    hpds.consents_as_filter = bool(getattr(args, "consents_as_filter", False))
    with_genomic = bool(args.genomic_dir)
    preflight = genomic_preflight(rep, args) if with_genomic else []
    health = hpds.health()
    if health != "UP":
        cause = startup_failure(args, logs) if with_genomic else None
        st = state(args.hpds_container) if with_genomic and args.hpds_container else None
        exited = st is not None and not st["running"]
        if with_genomic and (preflight or cause or exited):  # an HPDS with genomic settings that cannot start is a failure, and the cause is named
            rep.add("genomic.startup", "hpds", FAIL, f"the HPDS at {args.hpds} is {health}" + (f"; the container exited with code {st['exit']}" if exited else "")
                    + (f"; {cause}" if cause else "") + (f"; {preflight[0]}" if preflight else ""))
        else:
            rep.add("setup", "hpds", INCONCLUSIVE, f"the HPDS at {args.hpds} is {health}")
        return rep, {"setup": "hpds not up"}
    manifest = read_genomic_manifest(args.genomic_manifest) if with_genomic and args.genomic_manifest else None
    expect = None
    if with_genomic:
        check_genomic_config(rep, args, env_inspect)
        if args.genomic_expect:  # a real release: its own expectations, not the fixture's ids
            skip_fixture_checks(rep)
            expect, why = read_expect(args.genomic_expect)
            if expect is None:
                rep.add("genomic.expect", os.path.basename(args.genomic_expect), INCONCLUSIVE, f"no usable --genomic-expect: {why}")
        elif measured:  # a real release with no expectations file: measured, not compared
            skip_fixture_checks(rep, measured=True)
        elif not manifest or not manifest.get("variants"):
            rep.add("genomic.patients", "manifest", INCONCLUSIVE, "no usable --genomic-manifest: the expected genomic answers are not known")
        else:
            check_genomic_patients(rep, args, manifest, logs)
    groups, groups_unreadable = None, False
    if measured:
        groups, why = read_groups_file(args.genomic_groups) if args.genomic_groups else (None, None)
        if why:
            groups_unreadable = True
            rep.add("genomic.groups", os.path.basename(args.genomic_groups), INCONCLUSIVE, why)
    if args.genomic_only:
        return run_genomic_only(rep, args, hpds, expect, measured, groups, groups_unreadable, manifest, logs, t0)
    meta = read_store(args.store)
    if not meta:
        rep.add("setup", "store", INCONCLUSIVE, f"no partitions under {args.store}")
        return rep, {"setup": "no partitions"}
    if args.columnmeta_root:  # columnMeta.csv from elsewhere (a release's partitions/ has none): same partition names
        other = read_store(args.columnmeta_root)
        meta = {p: other.get(p) for p in meta}
        if not any(meta.values()):
            rep.add("setup", "columnmeta-root", INCONCLUSIVE, f"no columnMeta.csv for any partition under {args.columnmeta_root}")
    truth = None
    manifests = [(os.path.basename(m), read_manifest(m)) for m in args.manifest]
    if args.dataset:
        import dictgen

        try:
            truth = dictgen.load_truth(args.dataset)
        except SystemExit as e:
            rep.add("setup", "truth", INCONCLUSIVE, str(e))
        gfile = compare.lanemod.global_file(args.dataset)
        if truth is not None and pheno.GLOBAL_PARTITION in meta and os.path.isfile(gfile):  # the global partition of a lane-2 store
            truth[pheno.GLOBAL_PARTITION] = pheno.truth_global_partition(gfile)
        split = os.path.join(compare.WORK, args.dataset, "split", "split_manifest.json")
        if os.path.isfile(split):
            manifests.append(("split_manifest.json", read_manifest(split)))
    glob = [p for p in sorted(meta) if is_global(p, manifests)]
    names = set(meta) | {n for _, m in manifests for n in m}
    problems = layout_problems(names, manifests)
    for path in args.manifest:
        try:
            manifest_globals(path)
        except ValueError as e:
            problems.append((None, str(e)))
    if not problems and not glob:
        problems.append((None, "the global partition is listed in a manifest but is not in the store"))
    for name, why in problems:
        rep.add("global.layout", name or "layout", FAIL, why)
    if not problems:
        rep.add("global.layout", "layout", PASS, f"one global partition ({glob[0]})")
    all_parts = [p for p in sorted(meta) if p not in glob]
    if not all_parts:
        rep.add("setup", "store", INCONCLUSIVE, f"no study partitions under {args.store} (only the global partition)")
        return rep, {"setup": "no study partitions"}
    parts = all_parts[: args.max_partitions] if args.max_partitions else all_parts
    exp = expectations(parts + glob, meta, manifests, truth)
    sample = sample_concepts(parts + glob, meta, args.sample, rng)
    stigvars = read_stigvars(args.stigvars) if args.stigvars else []

    for name, url in (("open", args.open), ("api", args.api), ("dict", args.dict)):
        if not url and name in args.require:
            rep.add("setup", name, INCONCLUSIVE, f"--{name} is required and not given (the layer is not up)")
    opn = Client(args.open) if args.open else None
    api = api_client(args.api, args.user_id) if args.api else None
    for name, c in (("open", opn), ("api", api)):
        if c is not None and c.health() != "UP":
            rep.add("setup", name, INCONCLUSIVE, f"the {name} service at {c.base_url} is not UP")
            if name == "open":
                opn = None
            else:
                api = None

    for name, why in target_problems(args, inspect, env_inspect):  # asked about another store than the one it serves: no comparison is meaningful
        rep.add("setup", name, INCONCLUSIVE, why)
        if name == "open":
            opn = None
        else:
            api = None

    check_partitions(rep, hpds, parts + glob, meta, exp)
    check_concepts(rep, hpds, parts + glob, meta, sample)
    check_union(rep, hpds, parts, meta, truth, args.union_pairs, rng)
    check_missing(rep, hpds, parts, sample)
    if glob:
        check_global(rep, hpds, opn, glob, all_parts, meta, sample)
        check_studies_consents(rep, hpds, opn, glob, all_parts, meta, manifests)
    if expect or measured:
        check_genomic_release(rep, hpds, opn, release_consents(all_parts, glob), expect, args, logs, manifest, groups if groups is not None else all_parts, groups_unreadable)
    elif with_genomic and not args.genomic_expect and manifest and manifest.get("variants"):
        check_genomic_queries(rep, hpds, parts, manifest, args)
    if opn:
        check_open(rep, hpds, opn, parts, sample, stigvars, all_parts + glob)
        if stigvars:
            check_stigvars(rep, hpds, opn, stigvars, parts, meta, args.stigvar_limit)
        else:
            rep.add("stigvar.open", "list", INCONCLUSIVE, "no --stigvars file: nothing says what the open HPDS must not serve")
    else:
        rep.add("open.none", "open HPDS", SKIP, "no open-mode HPDS (--open)")
        if "stigvar" in args.require:
            rep.add("setup", "stigvar", INCONCLUSIVE, "--require stigvar and there is no open-mode HPDS to check")
    if api:
        check_api(rep, hpds, api, parts, meta, sample)
    else:
        rep.add("api.same", "query-service", SKIP, "no query-service (--api)")
    if args.dict:
        check_dictionary(rep, args.dict, parts, meta, args.dict_page_size, args.dict_max_pages, all_parts, glob)
    else:
        rep.add("dict.consent", "dictionary", SKIP, "no dictionary (--dict)")
    check_open_route(rep, opn, api, sample, args.obfuscation_threshold)
    if api and opn:  # the dictionary half belongs to the same check: a run with a dictionary and no API has nothing of it
        check_open_dictionary(rep, args.dict, {pheno.study_of(p) for p in all_parts}, exact=bool(args.dataset))
    return rep, {"partitions": len(parts), "global_partitions": glob, "sources": [n for n, _ in manifests] + (["truth"] if truth else []), "seconds": round(time.time() - t0, 1)}


def positive_seconds(text):
    n = float(text)
    if not n > 0:
        raise argparse.ArgumentTypeError("must be more than 0 seconds")
    return n


def non_negative(text):
    n = int(text)
    if n < 0:
        raise argparse.ArgumentTypeError("must be 0 (all) or more")
    return n


def parse(argv):
    ap = argparse.ArgumentParser(description="Headless QA battery for the partitioned PIC-SURE stack (counts only).")
    ap.add_argument("--hpds", required=True)
    ap.add_argument("--store", help="the partition root of the HPDS (required); with --genomic-only also one unpartitioned HPDS dataset directory (allObservationsStore.javabin "
                    "with columnMeta.csv, or with only columnMeta.javabin: then from the HPDS concept search), whose \\_consents\\ values are the consents of the "
                    "genomic queries")
    ap.add_argument("--open")
    ap.add_argument("--api")
    ap.add_argument("--dict")
    ap.add_argument("--dataset")
    ap.add_argument("--manifest", action="append", default=[])
    ap.add_argument("--stigvars")
    ap.add_argument("--stigvar-limit", type=non_negative, default=200, help="listed paths of the partitions searched and queried: at least one per study, the rest evenly spaced "
                    "in sorted order, so max(limit, number of studies) in all; 0 = every listed path of the partitions")
    ap.add_argument("--columnmeta-root", help="a directory with <partition>/columnMeta.csv when --store has none (a release's partitions/)")
    ap.add_argument("--genomic-dir", help="the genomic data directory mounted into the HPDS (all/<group>/<chromosome>/): the HPDS runs the BDC genomic settings; "
                    "checked before anything is asked, and the genomic checks run")
    ap.add_argument("--genomic-manifest", help="genomic.json of the fixture (genomic.py): the answers the genomic checks expect")
    ap.add_argument("--genomic-expect", help="genomic-expected.json (version 1) of a real genomic release: the exact expectations of the genomic gates (load, columns, "
                    "presence, groups, open); the fixture's ids are then not used (those checks are SKIPped) and genomic-<grain>.csv is written next to qa.json")
    ap.add_argument("--genomic-groups", help="with --genomic-dir and no --genomic-expect: a file of consent groups to count, one per line (phs123456.c1; blank lines and # comments "
                    "ignored); default the study partitions of a partitioned store")
    ap.add_argument("--genomic-only", action="store_true", help="with --genomic-dir: run the genomic checks only (the phenotype, union, global, open, stigvar, api and dict checks are "
                    "reported as not run); --store is required and may be one unpartitioned HPDS dataset directory")
    ap.add_argument("--consents-as-filter", action="store_true", help="with --genomic-only: send the consents as authorizationFilters [{conceptPath: \\_consents\\, values}] and no "
                    "userConsents (an HPDS whose query model has authorizationFilters and no userConsents)")
    ap.add_argument("--genomic-panel-presence", help="TSV of the genes (first column) whose union is the bounded presence filter (default fixtures/genomic-panel-presence.tsv)")
    ap.add_argument("--genomic-panel-chromosomes", help="TSV of chromosome and gene (first two columns): one gene per chromosome for the chromosome and annotation grains "
                    "(default fixtures/genomic-panel-chromosomes.tsv)")
    ap.add_argument("--genomic-min-group", type=non_negative, default=MIN_GROUP, help="a group is failed for showing no patient only when its index lists at least this many (default %(default)s)")
    ap.add_argument("--genomic-full-scan", action="store_true", help="also count the release as a whole: every annotation value with no gene, each presence-panel gene, any annotated variant")
    ap.add_argument("--genomic-budget", type=positive_seconds, default=GENOMIC_BUDGET, help="seconds a gating genomic query may take; over it the row is INCONCLUSIVE (default %(default)s)")
    ap.add_argument("--genomic-grain-budget", type=positive_seconds, default=GRAIN_BUDGET, help="seconds a non-gating genomic query may take; over it the row is SKIP (default %(default)s)")
    ap.add_argument("--genomic-scan-budget", type=positive_seconds, default=SCAN_BUDGET, help="seconds all the non-gating genomic queries may take together; when "
                    "spent, the rest of the scan is SKIP (default %(default)s)")
    ap.add_argument("--genomic-variants", type=int, default=40, help="fixture variants queried one by one (spread over the list)")
    ap.add_argument("--genomic-combined", type=int, default=3, help="partitions that get a phenotype + genomic query")
    ap.add_argument("--hpds-container", help="the container of --hpds, whose image label says what it serves (default: every HPDS container that is running)")
    ap.add_argument("--loader-jar-file", help="a file naming the RemoveConceptFromMetadata jar that made the open columnMeta of this run")
    ap.add_argument("--require", default="")
    ap.add_argument("--user-id", default=compare.DEFAULT_API_USER)
    ap.add_argument("--sample", type=int, default=5, help="concepts sampled per partition")
    ap.add_argument("--seed", type=int, default=1)
    ap.add_argument("--max-partitions", type=int, default=0, help="0 = every partition")
    ap.add_argument("--union-pairs", type=int, default=6)
    ap.add_argument("--obfuscation-threshold", type=int, default=10,
                    help="the threshold the query-service hides counts below (AGGREGATE_OBFUSCATION_CONSENT_THRESHOLD): the `< T` it answers must name it")
    ap.add_argument("--dict-page-size", type=int, default=500)
    ap.add_argument("--dict-max-pages", type=int, default=200)
    ap.add_argument("--report-dir", default=os.path.join(compare.WORK, "report", "qa"))
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args(argv)
    if args.genomic_expect and not args.genomic_dir:
        ap.error("--genomic-expect needs --genomic-dir")
    if (args.genomic_panel_presence or args.genomic_panel_chromosomes or args.genomic_full_scan) and not (args.genomic_dir and (args.genomic_expect or not args.genomic_manifest)):
        ap.error("--genomic-panel-presence, --genomic-panel-chromosomes and --genomic-full-scan need --genomic-dir of a release (not the fixture's --genomic-manifest)")
    if args.genomic_groups and not args.genomic_dir:
        ap.error("--genomic-groups needs --genomic-dir")
    if args.genomic_groups and (args.genomic_expect or args.genomic_manifest):
        ap.error("--genomic-groups is the group list of a run without --genomic-expect and without --genomic-manifest (with --genomic-expect the groups come from it)")
    args.require = {x.strip() for x in args.require.split(",") if x.strip()}
    if args.genomic_only:
        if not args.genomic_dir:
            ap.error("--genomic-only needs --genomic-dir")
        if args.genomic_manifest:
            ap.error("--genomic-only is a run of a real release: it does not take the fixture's --genomic-manifest")
        if args.require:
            ap.error(f"--require {','.join(sorted(args.require))}: --genomic-only does not run those layers")
    elif args.consents_as_filter:
        ap.error("--consents-as-filter is allowed only with --genomic-only")
    if not args.store:
        ap.error("--store is required" + (" with --genomic-only: the consents that authorize every genomic query come from the store (every study partition and the "
                                          "global partition, or the \\_consents\\ values of one unpartitioned dataset)" if args.genomic_only else ""))
    return args


OPEN_CONTAINER = "picsure-local-hpds-open"
QUERY_CONTAINER = "picsure-local-query"


def own_lane(args):
    """The store (laneN or dir) of the HPDS this run asks: from its container name, else from the flow directory of --store."""
    m = re.match(r"^picsure-local-hpds-(lane[123]|dir)$", getattr(args, "hpds_container", None) or "")
    if m:
        return m.group(1)
    store = os.path.realpath(args.store) if getattr(args, "store", None) else ""
    return compare.LANE_OF.get(os.path.basename(os.path.dirname(store))) if os.path.basename(store) == "store" else None


def served_stores(args, inspect):
    """What the open-mode HPDS and the query-service this run asks are serving, by the `local-stack.store` label of the running container:
    {container: store, or None when the container has no such label}. A container that is not running is not in it."""
    out = {}
    for flag, name in ((args.open, OPEN_CONTAINER), (args.api, QUERY_CONTAINER)):
        info = inspect(name) if flag else None
        if info:
            out[name] = info.get("store") or None
    return out


def target_problems(args, inspect=services_ref.inspect_container, env_inspect=compare.docker_inspect_env):
    """[(open|api, why)]: the services this run asks that are not serving the store it compares with (empty when they are, or when qa does not
    know its own store). The open-mode HPDS and the query-service are asked for the counts of --store: one that serves another lane's store, or does not
    say, would make the comparison meaningless."""
    lane = own_lane(args)
    if not lane or not getattr(args, "hpds_container", None):
        return []
    problems = []
    for name, store in served_stores(args, inspect).items():
        if store != lane:
            problems.append(("open" if name == OPEN_CONTAINER else "api",
                             f"{name} serves {store or 'an unknown store (no local-stack.store label)'}, this run asks {lane}"))
    why = compare.check_api_target(lane, env_inspect) if args.api else None
    if why and not any(k == "api" for k, _ in problems):
        problems.append(("api", why))
    return problems


def lane_two_load_json(args):
    """The load.json of the lane-2 store this run asks about, or None when the dataset cannot be told."""
    store = os.path.realpath(args.store) if getattr(args, "store", None) else ""
    if os.path.basename(store) == "store" and os.path.basename(os.path.dirname(store)) == compare.CSV:
        return os.path.join(os.path.dirname(store), "load.json")
    dataset = getattr(args, "dataset", None)
    if not dataset and os.path.basename(store) == "store":
        dataset = os.path.basename(os.path.dirname(os.path.dirname(store)))
    return os.path.join(compare.WORK, dataset, compare.CSV, "load.json") if dataset else None


def provenance(args, repo=services_ref.REPO, inspect=services_ref.inspect_container):
    """What is running, by commit: the hpds always, the query-service with --api, the dictionary with --dict. Loaders whose output the run used
    are part of it: the open columnMeta that a run generated with RemoveConceptFromMetadata names its jar in --loader-jar-file (a loader whose
    output was used when the open HPDS is up), and the CSVLoader named in the load.json of the lane-2 store, when any container this run asks
    serves that store. Which store each one serves is read from the running container (the HPDS container by its name, the open-mode HPDS and
    the query-service by their `local-stack.store` label), not from this run's own --store; one that does not say is an unknown, and so is a
    lane-2 store whose load.json names no jar."""
    names = ["hpds"] + (["query"] if args.api else []) + (["dict"] if args.dict else [])
    containers = dict(services_ref.CONTAINERS)
    if args.hpds_container:
        containers["hpds"] = [args.hpds_container] + (["picsure-local-hpds-open"] if args.open else [])
    served = served_stores(args, inspect)
    for store in served.values():  # the HPDS behind the query-service is part of what runs
        if store and re.match(r"^(lane[123]|dir)$", store) and args.hpds_container:
            c = "picsure-local-hpds-" + store
            if c not in containers["hpds"]:
                containers["hpds"].append(c)
    loaders = []
    if args.open and args.loader_jar_file and os.path.isfile(args.loader_jar_file):
        with open(args.loader_jar_file, encoding="utf-8") as f:
            loaders.append(f.read().strip())
    manifest = read_genomic_manifest(args.genomic_manifest) if getattr(args, "genomic_manifest", None) and args.genomic_dir else None
    if manifest and manifest.get("loader_jar"):  # the fixture's genomic store was written by this loader
        loaders.append(manifest["loader_jar"])
    stores = set(served.values()) | {own_lane(args)}
    unknown = ["%s (no store label)" % c for c, st in sorted(served.items()) if not st]
    if "lane2" in stores:
        lj = lane_two_load_json(args)
        loaders.append(compare.lane_loader_jar(lj) if lj else "")
    return services_ref.provenance(names, work=compare.WORK, repo=repo, containers=containers, inspect=inspect, loaders=loaders, unknown=unknown)


def print_provenance(prov):
    print(prov["line"])
    print("tooling: " + prov["tooling"])
    print("tests: " + prov["tests"])
    for m in prov["mismatches"]:
        print("warning: " + m)


def main(argv):
    args = parse(argv)
    prov = provenance(args)
    print_provenance(prov)
    print("scenario: " + scenario_label(args))
    rep, info = run(args)
    scenario = scenario_label(args) + (f"; consents: {info['consents']}" if info.get("consents") else "")
    if info.get("consents"):
        print("consents: " + info["consents"])
    summary = {"counts": rep.counts(), "exit": rep.exit_code(), "targets": {"hpds": args.hpds, "open": args.open, "api": args.api, "dict": args.dict},
               "provenance": prov, **info, "scenario": scenario}
    write_reports(rep, summary, args.report_dir)
    print_summary(rep, args.report_dir, args.verbose)
    c = rep.counts()
    verdict = {0: "PASS", 1: "FAIL", 2: "INCONCLUSIVE"}[rep.exit_code()]
    print(f"QA {verdict} [{result_label(args)}]: {c[PASS]} pass, {c[FAIL]} fail, {c[INCONCLUSIVE]} inconclusive, {c[SKIP]} skipped (report: {args.report_dir}/qa.json, qa.tsv)")
    return rep.exit_code()


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
