"""qa.py against fake services: the battery passes on a consistent stack and fails, check by check, on a stack that is wrong in one place.
No docker: the HPDS, the open-mode HPDS, the query-service and the dictionary are small HTTP servers over a few made-up partitions."""
import contextlib
import csv
import http.server
import io
import json
import os
import re
import shutil
import sys
import tempfile
import threading
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
STACK = os.path.dirname(HERE)
sys.path.insert(0, STACK)

import qa

STUDY_A, STUDY_B = "phs000000", "phs999999"
GLOBAL = "\\DCC Harmonized data set\\age\\"
STIG = "\\phs000000\\pht000001\\phv00000001\\Var 01\\"
V1, V2 = STIG, "\\phs000000\\pht000001\\phv00000002\\Var 02\\"
W1 = "\\phs999999\\pht000001\\phv00000001\\Var 01\\"
HARM = "DCC Harmonized data set"
H1, H2 = "\\DCC Harmonized data set\\one\\", "\\DCC Harmonized data set\\two\\"

CONSENTS = "\\_consents\\"
SOURCE_IDS = "\\_source_subject_id\\"
SAMPLE_IDS = "\\_source_sample_id\\"
ROOT = "\\_studies_consents\\"
EVERYONE = {1, 2, 3, 4, 5, 6, 7}  # patient 7 is in no study partition: only the global partition holds it

# partition -> {concept: set of patients}; phs000000.c1 and phs000000.c2 share patient 3, phs999999.c1 shares patient 3 as well; the one global
# partition holds the global variables for every patient
DATA = {
    "phs000000.c1": {V1: {1, 2, 3}, V2: {1, 3}, GLOBAL: {1, 2, 3}},
    "phs000000.c2": {V1: {3, 4}, GLOBAL: {3, 4}},
    "phs999999.c1": {W1: {3, 5, 6}, GLOBAL: {3, 5, 6}},
    "global": {CONSENTS: EVERYONE, SOURCE_IDS: EVERYONE, SAMPLE_IDS: EVERYONE, ROOT: EVERYONE, ROOT + STUDY_A + "\\": {1, 2, 3, 4},
               ROOT + STUDY_A + "\\c1\\": {1, 2, 3}, ROOT + STUDY_B + "\\": {3, 5, 6}},
}
OBS = 2  # observations per patient and concept


class Fake(http.server.BaseHTTPRequestHandler):
    """One configurable HPDS. cls attributes are set by the subclass factory."""
    require_filter = True
    union = "set"  # "sum" double counts patients of two partitions
    removed = ()  # concept paths the search does not list, and queries do not count
    hidden = ()  # concept paths the search does not list but queries still count
    none_reply = (200, "")  # what a query without consents gets when the filter is on
    data = DATA
    # the open route of the query-service (POST /hpds/open/query/sync): a CROSS_COUNT is answered with the root's count of the matching patients only
    threshold = 10  # counts below it are "< T", the others are rounded up to a multiple of half of it ("N ±T")
    open_style = "obfuscated"  # "exact": an integer; "below": always "< T"; "junk": a string that is no count; "list": a JSON list
    open_shift = 0  # added to the count before it is obfuscated
    open_shift_for = {}  # concept -> shift for the explorer request on that concept only
    open_status = 200
    open_secret = "SECRET-PATIENT-9"  # what a "junk" answer says: it must never be shown
    seen = None  # a list that gets (path, headers, body) of every request when set

    def reply(self, status, text, ctype="application/json"):
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.end_headers()
        self.wfile.write(text.encode())

    def do_GET(self):
        self.reply(200, '{"status":"UP"}')

    def partitions(self, consents):
        if not consents:
            return None if self.require_filter else list(self.data)
        return [c for c in consents if c in self.data]

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.seen is not None:
            self.seen.append((self.path, dict(self.headers), body))
        if self.path == "/hpds/open/query/sync":
            return self.open_answer(body)
        self.answer(body)

    def leaves(self, clause):
        if clause is None:
            return []
        if "phenotypicClauses" in clause:
            return [c for sub in clause["phenotypicClauses"] for c in self.leaves(sub)]
        return [clause["conceptPath"]]

    def open_answer(self, body):
        if self.open_status != 200:
            return self.reply(self.open_status, "no such route")
        q = body["query"]
        assert q["expectedResultType"] == "CROSS_COUNT" and "userConsents" not in q
        root = set().union(*[p.get(ROOT, set()) for p in self.data.values()])
        if not root:
            return self.reply(200, "{}")
        concepts = self.leaves(q.get("phenotypicClause"))
        members = set().union(*[p.get(concepts[0], set()) for p in self.data.values()]) if concepts else root
        n = len(members & root) + self.open_shift + sum(self.open_shift_for.get(c, 0) for c in concepts)
        half = max(self.threshold // 2, 1)
        if self.open_style == "exact":
            value = n
        elif self.open_style == "below" or n < self.threshold:
            value = f"< {self.threshold}"
        elif self.open_style == "junk":
            value = self.open_secret
        else:
            value = f"{-(-n // half) * half} \u00b1{self.threshold}"
        if self.open_style == "list":
            return self.reply(200, json.dumps([self.open_secret]))
        return self.reply(200, json.dumps({ROOT: value}))

    def answer(self, body):
        if self.path.endswith("/search"):
            term = str(body["query"])
            paths = {c for p in self.data.values() for c in p if term.lower() in c.lower() and c not in self.removed and c not in self.hidden}
            return self.reply(200, json.dumps({"results": {"phenotypes": {c: {} for c in paths}, "info": {}}, "searchQuery": term}))
        q = body["query"]
        consents = [c["value"] for c in q.get("userConsents") or []]
        parts = self.partitions(consents)
        if parts is None:
            return self.reply(*self.none_reply, "text/plain")
        clause = q.get("phenotypicClause")
        concept = clause["conceptPath"] if clause else None
        if q["expectedResultType"] == "OBSERVATION_CROSS_COUNT":
            c = q["select"][0]
            n = sum(len(self.data[p].get(c, ())) * OBS for p in parts)
            return self.reply(200, json.dumps({c: n}))
        sets = []
        for p in parts:
            if concept is None:
                sets.append(set().union(*self.data[p].values()))
            elif concept not in self.removed:
                sets.append(self.data[p].get(concept, set()))
        if self.union == "sum":
            return self.reply(200, str(sum(len(s) for s in sets)), "text/plain")
        return self.reply(200, str(len(set().union(*sets)) if sets else 0), "text/plain")

    def log_message(self, *a):
        pass


class FakeDict(http.server.BaseHTTPRequestHandler):
    """POST /concepts: the concepts of the datasets of the consents' studies, plus the global dataset. extra: (dataset, path) pairs added."""
    extra = ()  # (dataset, path) rows added for a request whose consents include that dataset's study (a global dataset: always)
    leaks = ()  # (dataset, path) rows added to every answer
    category = "dataset_id"  # the facet category that lists the studies ("" = no facets at all)
    studies = (STUDY_A, STUDY_B)  # the entries of that category
    empty = False  # no concept at all
    data = DATA

    def do_GET(self):
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b'{"status":"UP"}')

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path.startswith("/facets"):
            self.send_response(200)
            self.end_headers()
            self.wfile.write(json.dumps([{"name": self.category, "facets": [{"name": s} for s in self.studies]}] if self.category else []).encode())
            return
        studies = {c.split(".")[0] for c in body["consents"] if c in self.data} if body["consents"] else {STUDY_A, STUDY_B}  # no consents: the open request
        out = []
        for study in sorted(studies):
            seen = {c for p, cs in self.data.items() if p.split(".")[0] == study for c in cs if not c.startswith("\\DCC")}
            out += [{"dataset": study, "conceptPath": c} for c in sorted(seen)]
        if studies:
            out.append({"dataset": "DCC Harmonized data set", "conceptPath": GLOBAL})
        if studies:
            out += [{"dataset": d, "conceptPath": c} for d, c in self.extra if d in studies or d not in (STUDY_A, STUDY_B)]
            out += [{"dataset": d, "conceptPath": c} for d, c in self.leaks]
        if self.empty:
            out = []
        self.send_response(200)
        self.end_headers()
        self.wfile.write(json.dumps({"content": out, "totalElements": len(out)}).encode())

    def log_message(self, *a):
        pass


@contextlib.contextmanager
def serve(handler):
    srv = http.server.HTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        yield f"http://127.0.0.1:{srv.server_port}"
    finally:
        srv.shutdown()
        srv.server_close()


def variant(base, **attrs):
    return type("Variant", (base,), attrs)


def write_store(root, data=DATA, skew=None):
    """columnMeta.csv per partition from DATA; skew = {(partition, concept): observation count to write instead}."""
    for p, concepts in data.items():
        os.makedirs(os.path.join(root, p))
        with open(os.path.join(root, p, "columnMeta.csv"), "w", newline="") as f:
            w = csv.writer(f)
            for path, pats in sorted(concepts.items()):
                obs = (skew or {}).get((p, path), len(pats) * OBS)
                w.writerow([path, 8, 0, "false", "", 1.0, 9.0, 0, 10, obs, len(pats)])


class QaTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = os.path.join(self.tmp.name, "store")
        write_store(self.store)
        self.manifest = os.path.join(self.tmp.name, "manifest.json")
        self.write_manifest({p: {"patients": len(set().union(*c.values())), "observations": sum(len(s) for s in c.values()) * OBS} for p, c in DATA.items()})
        self.stig = os.path.join(self.tmp.name, "stig.txt")
        with open(self.stig, "w") as f:
            f.write(STIG + "\n")

    def tearDown(self):
        self.tmp.cleanup()

    def write_manifest(self, parts):
        with open(self.manifest, "w") as f:
            json.dump({"partitions": [dict(name=p, **v) for p, v in parts.items()]}, f)

    def run_qa(self, hpds, opn=None, api=None, dic=None, extra=()):
        argv = ["--hpds", hpds, "--store", self.store, "--manifest", self.manifest, "--report-dir", os.path.join(self.tmp.name, "report"), "--sample", "3"]
        for flag, url in (("--open", opn), ("--api", api), ("--dict", dic)):
            if url:
                argv += [flag, url]
        rep, _ = qa.run(qa.parse(argv + list(extra)))
        return rep

    def failing(self, rep):
        return {r["check"] for r in rep.results if r["status"] == qa.FAIL}

    def test_a_consistent_stack_passes(self):
        with serve(variant(Fake)) as hpds, serve(variant(Fake, require_filter=False, removed=(STIG,))) as opn, serve(variant(Fake)) as api, serve(FakeDict) as dic:
            rep = self.run_qa(hpds, opn, api, dic, ["--stigvars", self.stig])
        self.assertEqual(self.failing(rep), set())
        self.assertEqual(rep.exit_code(), 0)
        checks = {r["check"] for r in rep.results if r["status"] == qa.PASS}
        self.assertTrue({"partition.patients", "concept.sample", "union", "consent.missing", "consent.none", "open.none", "open.consents", "stigvar.open",
                         "api.same", "dict.consent", "dict.study_paths", "dict.global_paths", "dict.unknown"} <= checks)

    def run_qa_asking(self, inspect, env_inspect, opn=None, api=None, extra=()):
        with serve(variant(Fake)) as hpds:
            argv = ["--hpds", hpds, "--store", self.store, "--manifest", self.manifest, "--report-dir", os.path.join(self.tmp.name, "report"), "--sample", "3",
                    "--hpds-container", "picsure-local-hpds-lane3"]
            for flag, url in (("--open", opn), ("--api", api)):
                if url:
                    argv += [flag, url]
            rep, _ = qa.run(qa.parse(argv + list(extra)), inspect, env_inspect)
        return rep

    def test_services_that_serve_another_store_are_a_setup_problem_and_are_not_compared(self):
        def inspect(store):
            return lambda name: {"sha": "a" * 40, "ref": "r", "via": "v", "store": store}
        env = {"lane2": ["HPDS_AUTH_URL=http://hpds-lane2:8080/PIC-SURE"], "lane3": ["HPDS_AUTH_URL=http://hpds-lane3:8080/PIC-SURE"]}
        with serve(variant(Fake, require_filter=False, removed=(STIG,))) as opn, serve(variant(Fake)) as api:
            rep = self.run_qa_asking(inspect("lane3"), lambda c: env["lane3"], opn, api, ["--stigvars", self.stig])
            self.assertEqual(rep.exit_code(), 0)  # the stores match
            rep = self.run_qa_asking(inspect("lane2"), lambda c: env["lane2"], opn, api, ["--stigvars", self.stig])
        self.assertEqual(rep.exit_code(), 2)
        setup = [r for r in rep.results if r["check"] == "setup"]
        self.assertEqual({r["case"] for r in setup}, {"open", "api"})
        self.assertTrue(all("lane2" in r["detail"] for r in setup))
        self.assertEqual({r["check"] for r in rep.results if r["status"] == qa.SKIP}, {"open.none", "api.same", "api.open", "dict.consent", "global.served", "global.studies_consents"})  # neither was compared

    def test_missing_targets_are_skipped_unless_required(self):
        with serve(variant(Fake)) as hpds:
            rep = self.run_qa(hpds)
            self.assertEqual(rep.exit_code(), 0)
            self.assertEqual({r["check"] for r in rep.results if r["status"] == qa.SKIP}, {"open.none", "api.same", "api.open", "dict.consent", "global.served", "global.studies_consents"})
            rep = self.run_qa(hpds, extra=["--require", "open,dict"])
        self.assertEqual(rep.exit_code(), 2)
        self.assertEqual(sum(1 for r in rep.results if r["check"] == "setup" and r["status"] == qa.INCONCLUSIVE), 2)

    def test_a_patient_counted_twice_fails_the_union_check(self):
        with serve(variant(Fake, union="sum")) as hpds:
            rep = self.run_qa(hpds)
        self.assertIn("union", self.failing(rep))
        self.assertEqual(rep.exit_code(), 1)

    def test_a_wrong_manifest_count_fails_the_partition_check(self):
        self.write_manifest({"phs000000.c1": {"patients": 4, "observations": 10}})
        with serve(variant(Fake)) as hpds:
            rep = self.run_qa(hpds)
        bad = [r for r in rep.results if r["status"] == qa.FAIL]
        self.assertEqual({r["check"] for r in bad}, {"partition.patients", "partition.observations"})
        self.assertTrue(all(r["case"] == "phs000000.c1" for r in bad))

    def test_a_concept_count_that_differs_from_columnmeta_fails(self):
        os.rename(self.store, self.store + ".old")
        write_store(self.store, skew={("phs000000.c1", V1): 99})
        with serve(variant(Fake)) as hpds:
            rep = self.run_qa(hpds, extra=["--sample", "20"])
        self.assertIn("concept.sample", self.failing(rep))

    def test_no_source_of_truth_is_inconclusive_not_a_pass(self):
        self.write_manifest({})
        with serve(variant(Fake)) as hpds:
            rep = self.run_qa(hpds)
        self.assertEqual(rep.exit_code(), 2)
        self.assertEqual({r["check"] for r in rep.results if r["status"] == qa.INCONCLUSIVE}, {"partition.patients"})

    def test_no_consents_is_refused_only_by_a_clean_answer(self):
        for reply in ((500, "boom"), (403, "Resource is locked"), (502, "")):
            with serve(variant(Fake, none_reply=reply)) as hpds:
                rep = self.run_qa(hpds)
            self.assertIn("consent.none", self.failing(rep), reply)
        with serve(variant(Fake, none_reply=(403, "forbidden"))) as hpds:
            self.assertNotIn("consent.none", self.failing(self.run_qa(hpds)))

    def test_refusal(self):
        self.assertEqual(qa.refusal(None, "refused")[0], False)
        self.assertEqual(qa.refusal(503, "")[0], False)
        self.assertEqual(qa.refusal(403, "Resource is locked")[0], False)
        self.assertEqual(qa.refusal(200, "12")[0], False)
        self.assertEqual(qa.refusal(200, "")[0], True)
        self.assertEqual(qa.refusal(400, "missing consents")[0], True)

    def test_a_filter_that_answers_without_consents_fails(self):
        with serve(variant(Fake, require_filter=False)) as hpds:
            rep = self.run_qa(hpds)
        self.assertIn("consent.none", self.failing(rep))

    def test_an_unknown_consent_that_counts_fails(self):
        class Wrong(Fake):
            def partitions(self, consents):
                return list(self.data) if "unknown.c9" in consents else super().partitions(consents)

        with serve(Wrong) as hpds:
            rep = self.run_qa(hpds)
        self.assertIn("consent.missing", self.failing(rep))

    def test_open_without_consents_must_see_every_partition(self):
        with serve(variant(Fake)) as hpds, serve(variant(Fake, require_filter=True)) as opn:
            rep = self.run_qa(hpds, opn)
        self.assertIn("open.none", self.failing(rep))

    def test_a_listed_path_in_the_open_search_fails(self):
        with open(self.stig, "w") as f:
            f.write(f"{V1}\n{V2}\n")
        with serve(variant(Fake)) as hpds, serve(variant(Fake, require_filter=False, removed=(V1,))) as opn:
            rep = self.run_qa(hpds, opn, extra=["--stigvars", self.stig])
        bad = [r for r in rep.results if r["check"] == "stigvar.open" and r["status"] == qa.FAIL]
        self.assertTrue(bad)
        self.assertIn(f"search {V2}", [r["case"] for r in bad])
        self.assertNotIn(f"search {V1}", [r["case"] for r in bad])

    def test_a_listed_concept_the_open_hpds_still_counts_fails_even_when_the_search_hides_it(self):
        with open(self.stig, "w") as f:
            f.write(f"{V1}\n{V2}\n")
        with serve(variant(Fake)) as hpds, serve(variant(Fake, require_filter=False, removed=(V2,), hidden=(V1,))) as opn:
            rep = self.run_qa(hpds, opn, extra=["--stigvars", self.stig])
        bad = [r for r in rep.results if r["check"] == "stigvar.open" and r["status"] == qa.FAIL]
        self.assertEqual([r["case"] for r in bad], [f"query {V1}"])

    def test_a_listed_path_does_not_hide_the_paths_below_it(self):
        parent, child = "\\phs000000\\pht000002\\", "\\phs000000\\pht000002\\phv00000001\\Var 01\\"
        data = {"phs000000.c1": {parent: {1, 2}, child: {1, 2, 3}, GLOBAL: {1, 2, 3}}}
        store = os.path.join(self.tmp.name, "store2")
        write_store(store, data)
        with open(self.stig, "w") as f:
            f.write(parent + "\n")
        argv = ["--store", store, "--report-dir", os.path.join(self.tmp.name, "report"), "--sample", "3", "--stigvars", self.stig]
        # the parent is removed, the child is not and is searched and counted: exact matching means that is not a failure
        with serve(variant(Fake, data=data)) as hpds, serve(variant(Fake, data=data, require_filter=False, removed=(parent,))) as opn:
            rep, _ = qa.run(qa.parse(["--hpds", hpds, "--open", opn] + argv))
        self.assertFalse([r for r in rep.results if r["check"].startswith("stigvar") and r["status"] == qa.FAIL])
        cases = [r["case"] for r in rep.results if r["check"] == "stigvar.open"]
        self.assertIn(f"search {parent}", cases)
        self.assertFalse([c for c in cases if child in c])
        # the parent itself still served is a failure
        with serve(variant(Fake, data=data)) as hpds, serve(variant(Fake, data=data, require_filter=False)) as opn:
            rep, _ = qa.run(qa.parse(["--hpds", hpds, "--open", opn] + argv))
        self.assertIn(f"search {parent}", [r["case"] for r in rep.results if r["check"] == "stigvar.open" and r["status"] == qa.FAIL])
        # the open-mode comparison still samples a concept below a listed path
        rep = qa.Report()
        with serve(variant(Fake, data=data)) as hpds, serve(variant(Fake, data=data, require_filter=False)) as opn:
            qa.check_open(rep, qa.Client(hpds), qa.Client(opn), ["phs000000.c1"], {"phs000000.c1": [parent, child]}, frozenset([parent]))
        cases = [r["case"] for r in rep.results]
        self.assertIn(f"phs000000.c1 REQUIRED {child}", cases)
        self.assertNotIn(f"phs000000.c1 REQUIRED {parent}", cases)

    def big_list(self, n, present):
        return [f"\\phs000000\\pht{i:06d}\\phv{i:08d}\\Var\\" for i in range(n)] + list(present)

    def test_a_large_list_is_checked_with_bounded_calls(self):
        present = [f"\\phs000000\\pht900000\\phv{i:08d}\\Var\\" for i in range(300)]
        data = {"phs000000.c1": {c: {1, 2} for c in present + [GLOBAL]}}
        entries = self.big_list(120000, present)
        with open(self.stig, "w") as f:
            f.write("\n".join(entries) + "\n")
        calls = {"open": 0, "hpds": 0}

        def counting(name):
            return variant(Fake, data=data, require_filter=name == "hpds", removed=set(present) if name == "open" else (),
                           do_POST=lambda self: (calls.__setitem__(name, calls[name] + 1), Fake.do_POST(self))[1])

        stigvars = qa.read_stigvars(self.stig)
        self.assertEqual(len(stigvars), 120300)
        meta = {"phs000000.c1": {c: {} for c in data["phs000000.c1"]}}
        rep = qa.Report()
        with serve(counting("hpds")) as hpds, serve(counting("open")) as opn:
            qa.check_stigvars(rep, qa.Client(hpds), qa.Client(opn), stigvars, ["phs000000.c1"], meta, 25)
        self.assertEqual(calls["hpds"], 25)
        self.assertEqual(calls["open"], 50)  # a search and a query per checked path
        self.assertFalse([r for r in rep.results if r["status"] == qa.FAIL])
        self.assertEqual([r["status"] for r in rep.results if r["check"] == "stigvar.control"], [qa.PASS] * 25)
        cover = [r for r in rep.results if r["case"] == "coverage"]
        self.assertEqual(len(cover), 1)
        self.assertIn("120300 listed, 300 in the partitions, 120000 in no examined partition (not checked), 25 checked", cover[0]["detail"])
        self.assertLess(len(rep.results), 100)
        # the same list gives the same sample
        rep2 = qa.Report()
        with serve(counting("hpds")) as hpds, serve(counting("open")) as opn:
            qa.check_stigvars(rep2, qa.Client(hpds), qa.Client(opn), stigvars, ["phs000000.c1"], meta, 25)
        self.assertEqual([r["case"] for r in rep.results], [r["case"] for r in rep2.results])

    def test_every_study_with_a_listed_path_is_checked_whatever_the_limit(self):
        studies = [f"phs{n:06d}" for n in range(100, 140)]
        big = {s: [f"\\{s}\\pht000001\\phv{i:08d}\\Var\\" for i in range(40)] for s in studies[:-1]}
        lone = f"\\{studies[-1]}\\pht000001\\phv00000001\\Var\\"  # the one listed path of the last study
        data = {f"{s}.c1": {c: {1} for c in cs + [GLOBAL]} for s, cs in big.items()}
        data[f"{studies[-1]}.c1"] = {lone: {1}, GLOBAL: {1}}
        meta = {p: {c: {} for c in d} for p, d in data.items()}
        listed = frozenset(c for cs in big.values() for c in cs) | {lone}
        rep = qa.Report()
        with serve(variant(Fake, data=data)) as hpds, serve(variant(Fake, data=data, require_filter=False, removed=listed)) as opn:
            qa.check_stigvars(rep, qa.Client(hpds), qa.Client(opn), listed, sorted(data), meta, 10)
        searched = {r["case"][len("search "):] for r in rep.results if r["case"].startswith("search ")}
        self.assertLess(10, len(studies))  # the limit is smaller than the number of studies, so the total is the number of studies
        self.assertIn(lone, searched)
        self.assertEqual({p.split("\\")[1] for p in searched}, set(studies))
        self.assertEqual(len(searched), len(studies))
        again = qa.Report()
        with serve(variant(Fake, data=data)) as hpds, serve(variant(Fake, data=data, require_filter=False, removed=listed)) as opn:
            qa.check_stigvars(again, qa.Client(hpds), qa.Client(opn), listed, sorted(data), meta, 10)
        self.assertEqual([r["case"] for r in rep.results], [r["case"] for r in again.results])
        # a limit above the number of studies fills evenly up to the limit
        self.assertEqual(len(qa.stratified({p: {p.split("\\")[1]} for p in listed}, 100)), 100)

    def test_the_coverage_is_printed_in_the_summary(self):
        rep = qa.Report()
        rep.add("stigvar.open", "coverage", qa.SKIP, "5 listed, 3 in the partitions, 2 in no examined partition (not checked), 3 checked")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            qa.print_summary(rep, self.tmp.name, False)
        self.assertIn("stigvar coverage: 5 listed, 3 in the partitions", out.getvalue())

    def test_without_columnmeta_the_coverage_says_membership_is_unknown(self):
        rep = qa.Report()
        with serve(variant(Fake)) as hpds, serve(variant(Fake, require_filter=False)) as opn:
            qa.check_stigvars(rep, qa.Client(hpds), qa.Client(opn), frozenset([V1]), ["phs000000.c1"], {"phs000000.c1": None}, 5)
        cover = [r for r in rep.results if r["case"] == "coverage"][0]["detail"]
        self.assertIn("unknown", cover)
        self.assertNotIn("in no examined partition", cover)

    def test_a_negative_stigvar_limit_is_a_usage_error(self):
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as cm:
            qa.parse(["--hpds", "h", "--store", "s", "--stigvar-limit", "-1"])
        self.assertEqual(cm.exception.code, 2)

    def test_stigvar_limit_zero_checks_every_listed_path_of_the_partitions(self):
        present = [f"\\phs000000\\pht900000\\phv{i:08d}\\Var\\" for i in range(30)]
        data = {"phs000000.c1": {c: {1, 2} for c in present + [GLOBAL]}}
        meta = {"phs000000.c1": {c: {} for c in data["phs000000.c1"]}}
        rep = qa.Report()
        with serve(variant(Fake, data=data)) as hpds, serve(variant(Fake, data=data, require_filter=False, removed=set(present))) as opn:
            qa.check_stigvars(rep, qa.Client(hpds), qa.Client(opn), frozenset(present) | {"\\nowhere\\"}, ["phs000000.c1"], meta, 0)
        self.assertEqual(len([r for r in rep.results if r["case"].startswith("search ")]), 30)
        self.assertEqual(qa.parse(["--hpds", "h", "--store", "s"]).stigvar_limit, 200)

    def test_a_list_that_matches_nothing_in_the_data_is_inconclusive(self):
        with open(self.stig, "w") as f:
            f.write("\\phs000000\\nothing\\here\\\n")
        with serve(variant(Fake)) as hpds, serve(variant(Fake, require_filter=False)) as opn:
            rep = self.run_qa(hpds, opn, extra=["--stigvars", self.stig])
        self.assertEqual(self.failing(rep), set())
        self.assertEqual(rep.exit_code(), 2)
        self.assertEqual({r["check"] for r in rep.results if r["status"] == qa.INCONCLUSIVE}, {"stigvar.control"})

    def test_an_open_hpds_without_a_stigvar_list_is_inconclusive(self):
        with serve(variant(Fake)) as hpds, serve(variant(Fake, require_filter=False)) as opn:
            rep = self.run_qa(hpds, opn)
        self.assertEqual(rep.exit_code(), 2)
        self.assertEqual({r["check"] for r in rep.results if r["status"] == qa.INCONCLUSIVE}, {"stigvar.open"})

    def test_requiring_stigvar_without_an_open_hpds_is_a_setup_problem(self):
        with serve(variant(Fake)) as hpds:
            rep = self.run_qa(hpds, extra=["--require", "stigvar"])
        self.assertEqual(rep.exit_code(), 2)

    def test_partitions_without_columnmeta_csv_make_the_dictionary_path_checks_inconclusive(self):
        release = os.path.join(self.tmp.name, "release")
        for p in DATA:
            os.makedirs(os.path.join(release, p))
        self.store = release
        with serve(variant(Fake)) as hpds, serve(FakeDict) as dic:
            rep = self.run_qa(hpds, dic=dic)
            self.assertEqual(self.failing(rep), set())
            self.assertEqual({r["check"] for r in rep.results if r["status"] == qa.INCONCLUSIVE and r["check"].startswith("dict.")},
                             {"dict.study_paths", "dict.global_paths"})
            # the same partitions with the csv files from another directory
            root = os.path.join(self.tmp.name, "flow")
            write_store(root)
            rep = self.run_qa(hpds, dic=dic, extra=["--columnmeta-root", root])
        self.assertEqual({r["check"] for r in rep.results if r["status"] == qa.INCONCLUSIVE} & {"dict.study_paths", "dict.global_paths"}, set())
        self.assertTrue(any(r["check"] == "dict.study_paths" and r["status"] == qa.PASS for r in rep.results))

    def test_a_sampled_run_still_knows_the_other_studies(self):
        with serve(variant(Fake)) as hpds, serve(variant(FakeDict, leaks=((STUDY_B, W1),))) as dic:
            rep = self.run_qa(hpds, dic=dic, extra=["--max-partitions", "1"])
        self.assertIn("dict.consent", self.failing(rep))

    def test_the_query_service_must_answer_what_the_hpds_answers(self):
        class Drift(Fake):
            def answer(self, body):
                q = body["query"]
                if q["expectedResultType"] == "COUNT" and not q.get("phenotypicClause") and len(q["userConsents"]) == 1:
                    return self.reply(200, "7", "text/plain")
                return super().answer(body)

        with serve(variant(Fake)) as hpds, serve(Drift) as api:
            rep = self.run_qa(hpds, api=api)
        self.assertIn("api.same", self.failing(rep))

    def test_dictionary_concepts_of_another_study_fail(self):
        with serve(variant(Fake)) as hpds, serve(variant(FakeDict, leaks=((STUDY_B, W1),))) as dic:
            rep = self.run_qa(hpds, dic=dic)
        self.assertIn("dict.consent", self.failing(rep))

    def test_dictionary_paths_missing_from_the_partitions_fail(self):
        with serve(variant(Fake)) as hpds, serve(variant(FakeDict, extra=((STUDY_A, "\\phs000000\\pht000009\\nope\\"),))) as dic:
            rep = self.run_qa(hpds, dic=dic)
        self.assertEqual(self.failing(rep), {"dict.study_paths"})

    def test_global_paths_are_compared_apart_from_study_paths(self):
        with serve(variant(Fake)) as hpds, serve(variant(FakeDict, extra=(("DCC Harmonized data set", "\\DCC Harmonized data set\\ghost\\"),))) as dic:
            rep = self.run_qa(hpds, dic=dic)
        self.assertEqual(self.failing(rep), {"dict.global_paths"})
        failing = [(r["case"], r["detail"]) for r in rep.results if r["status"] == qa.FAIL]
        self.assertEqual([c for c, _ in failing], [HARM])
        self.assertIn("ghost", failing[0][1])
        self.assertEqual({r["status"] for r in rep.results if r["check"] == "dict.global_paths" and r["case"] != HARM}, {qa.PASS})

    def harmonized_release(self, a=(), b=(), glob=()):
        """DATA where phs000000 holds the harmonized paths in `a`, phs999999 those in `b`, the global partition those in `glob`, and GLOBAL only phs000000;
        returns the fake authorized HPDS and dictionary classes (the dictionary returns H1 and H2 for the consents of every study)."""
        data = {p: dict(c) for p, c in DATA.items()}
        del data["phs999999.c1"][GLOBAL]
        for h in a:
            data["phs000000.c1"][h] = {1}
        for h in b:
            data["phs999999.c1"][h] = {3}
        for h in glob:
            data["global"][h] = {1}
        auth, _ = self.global_release(data=data)
        return auth, variant(FakeDict, data=data, extra=((HARM, H1), (HARM, H2)))

    def harmonized_rows(self, rep):
        study = {r["case"]: r for r in rep.results if r["check"] == "dict.global_paths" and r["case"] in (STUDY_A, STUDY_B)}
        union = [r for r in rep.results if r["check"] == "dict.global_paths" and r["case"] not in (STUDY_A, STUDY_B)]
        return study, union

    def test_studies_each_holding_part_of_the_harmonized_paths_pass_together(self):
        auth, dic_cls = self.harmonized_release(a=(H1,), b=(H2,))
        with serve(auth) as hpds, serve(dic_cls) as dic:
            rep = self.run_qa(hpds, dic=dic)
        self.assertEqual(self.failing(rep), set())
        study, union = self.harmonized_rows(rep)
        self.assertEqual({s: (r["status"], r["detail"], r["expected"], r["got"]) for s, r in study.items()},
                         {STUDY_A: (qa.PASS, "holds 2 of 3 global paths", 3, 2), STUDY_B: (qa.PASS, "holds 1 of 3 global paths", 3, 1)})
        self.assertEqual([(r["case"], r["status"], r["expected"], r["got"]) for r in union], [(HARM, qa.PASS, 0, 0)])
        self.assertIn("from 2 of 2 studies", union[0]["detail"])
        self.assertNotIn("holding none", union[0]["detail"])

    def test_a_study_that_holds_none_of_the_harmonized_paths_passes_and_is_named(self):
        auth, dic_cls = self.harmonized_release(a=(H1, H2))
        with serve(auth) as hpds, serve(dic_cls) as dic:
            rep = self.run_qa(hpds, dic=dic)
        self.assertEqual(self.failing(rep), set())
        study, union = self.harmonized_rows(rep)
        self.assertEqual((study[STUDY_B]["status"], study[STUDY_B]["detail"], study[STUDY_B]["got"]), (qa.PASS, "holds 0 of 3 global paths", 0))
        self.assertEqual((union[0]["status"], union[0]["case"]), (qa.PASS, HARM))
        self.assertIn(f"studies holding none: {STUDY_B}", union[0]["detail"])
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            qa.print_summary(rep, self.tmp.name, False)
        self.assertIn(f"  harmonized coverage ({HARM}): 2 studies, 3 paths; 1 hold none: {STUDY_B}", out.getvalue().splitlines())

    def test_a_harmonized_path_held_only_by_a_study_that_is_not_sampled_is_found(self):
        auth, dic_cls = self.harmonized_release(a=(H1,), b=(H2,))
        with serve(auth) as hpds, serve(dic_cls) as dic:
            rep = self.run_qa(hpds, dic=dic, extra=["--max-partitions", "1"])
        self.assertEqual(self.failing(rep), set())
        study, union = self.harmonized_rows(rep)
        self.assertEqual(set(study), {STUDY_A})
        self.assertEqual([(r["case"], r["status"]) for r in union], [(HARM, qa.PASS)])

    def test_a_harmonized_path_held_only_by_the_global_partition_is_found(self):
        auth, dic_cls = self.harmonized_release(a=(H1,), glob=(H2,))
        with serve(auth) as hpds, serve(dic_cls) as dic:
            rep = self.run_qa(hpds, dic=dic)
        self.assertEqual(self.failing(rep), set())

    def test_a_harmonized_path_in_no_partition_fails_the_dataset_row_and_a_partition_without_columnmeta_makes_it_inconclusive(self):
        auth, dic_cls = self.harmonized_release(a=(H1,))  # H2 is returned and held by no partition
        with serve(auth) as hpds, serve(dic_cls) as dic:
            rep = self.run_qa(hpds, dic=dic)
            study, union = self.harmonized_rows(rep)
            self.assertEqual([(r["case"], r["status"], r["got"]) for r in union], [(HARM, qa.FAIL, 1)])
            self.assertIn(H2, union[0]["detail"])
            self.assertEqual({r["status"] for r in study.values()}, {qa.PASS})
            os.remove(os.path.join(self.store, "phs999999.c1", "columnMeta.csv"))
            rep = self.run_qa(hpds, dic=dic)
        study, union = self.harmonized_rows(rep)
        self.assertEqual([(r["case"], r["status"]) for r in union], [(HARM, qa.INCONCLUSIVE)])
        self.assertIn("phs999999.c1", union[0]["detail"])
        self.assertEqual((study[STUDY_A]["status"], study[STUDY_B]["status"]), (qa.PASS, qa.INCONCLUSIVE))

    def test_a_partition_without_columnmeta_does_not_fail_harmonized_paths_that_are_all_found(self):
        auth, dic_cls = self.harmonized_release(a=(H1, H2))
        with serve(auth) as hpds, serve(dic_cls) as dic:
            os.remove(os.path.join(self.store, "phs999999.c1", "columnMeta.csv"))
            rep = self.run_qa(hpds, dic=dic)
        study, union = self.harmonized_rows(rep)
        self.assertEqual([(r["case"], r["status"]) for r in union], [(HARM, qa.PASS)])
        self.assertNotIn("holding none", union[0]["detail"])  # its columnMeta is unknown: it cannot be told to hold none

    def test_a_global_concept_without_a_dataset_id_has_its_own_row(self):
        auth, dic_cls = self.harmonized_release(a=(H1, H2))
        with serve(auth) as hpds, serve(variant(dic_cls, extra=((None, H1),))) as dic:
            rep = self.run_qa(hpds, dic=dic)
        _, union = self.harmonized_rows(rep)
        self.assertEqual(sorted((r["case"], r["status"]) for r in union), [(HARM, qa.PASS), ("unknown dataset", qa.PASS)])

    def test_the_harmonized_paths_change_no_row_of_another_check(self):
        def rows(rep):
            return sorted((r["check"], r["case"], r["status"], str(r["expected"]), str(r["got"]), r["detail"]) for r in rep.results if r["check"] != "dict.global_paths")
        with serve(variant(Fake)) as hpds, serve(FakeDict) as dic:
            plain = rows(self.run_qa(hpds, dic=dic))
        auth, dic_cls = self.harmonized_release(a=(H1,))
        with serve(auth) as hpds, serve(dic_cls) as dic:
            ghost = rows(self.run_qa(hpds, dic=dic))
        self.assertEqual([r for r in plain if r[0].startswith("dict.")], [r for r in ghost if r[0].startswith("dict.")])

    def test_an_unreachable_hpds_is_a_setup_problem(self):
        rep = self.run_qa("http://127.0.0.1:9")
        self.assertEqual(rep.exit_code(), 2)
        self.assertEqual([r["check"] for r in rep.results], ["setup"])

    def test_reports_hold_counts_and_paths_only(self):
        with serve(variant(Fake)) as hpds:
            rep = self.run_qa(hpds)
        out = os.path.join(self.tmp.name, "report")
        qa.write_reports(rep, {"exit": rep.exit_code()}, out)
        with open(os.path.join(out, "qa.json")) as f:
            data = json.load(f)
        self.assertEqual(data["summary"]["exit"], 0)
        with open(os.path.join(out, "qa.tsv")) as f:
            lines = f.read().splitlines()
        self.assertEqual(lines[0], "status\tcheck\tcase\texpected\tgot\tdetail")
        self.assertEqual(len(lines) - 1, len(rep.results))

    def test_listed_is_an_exact_match(self):
        listed = frozenset(["\\A\\B\\"])
        self.assertTrue(qa.listed("\\A\\B\\", listed))
        self.assertFalse(qa.listed("\\A\\B\\C\\", listed))
        self.assertFalse(qa.listed("\\A\\Bc\\", listed))
        self.assertFalse(qa.listed("\\A\\", listed))

    def test_manifest_shapes(self):
        for body in ({"partitions": [{"name": "P", "patients": 3, "rows": 9}]}, {"partitions": [{"name": "P", "observationsWritten": 7}]},
                     {"partitions": {"P": {"patients": 3}}}):
            with open(self.manifest, "w") as f:
                json.dump(body, f)
            m = qa.read_manifest(self.manifest)
            self.assertEqual(list(m), ["P"])
        self.assertEqual(qa.read_manifest(self.manifest)["P"], {"patients": 3})

    def global_release(self, name="global", kind=True, data=None, extra_parts=(), globals_field="global"):
        """A release in the global layout whose global partition is called `name`; returns the fake authorized and open HPDS classes."""
        data = {(name if p == "global" else p): v for p, v in (data or DATA).items()}
        self.store = os.path.join(tempfile.mkdtemp(dir=self.tmp.name), "store")
        write_store(self.store, data)
        parts = []
        for p, c in data.items():
            e = {"name": p, "patients": len(set().union(*c.values())), "observations": sum(len(s) for s in c.values()) * OBS}
            if kind:
                e["kind"] = "global" if p in ("global", "_global") else "study"
            parts.append(e)
        source = {} if globals_field is None else {"globals": globals_field}
        with open(self.manifest, "w") as f:
            json.dump({"schema": 2, "source": source, "partitions": parts + list(extra_parts)}, f)
        return variant(Fake, data=data), variant(Fake, data=data, require_filter=False)

    def layout(self, rep):
        return [(r["case"], r["status"], r["detail"]) for r in rep.results if r["check"] == "global.layout"]

    def test_manifest_kind_and_globals_are_read(self):
        self.global_release()
        m = qa.read_manifest(self.manifest)
        self.assertEqual(m["global"]["kind"], "global")
        self.assertEqual(m["phs000000.c1"]["kind"], "study")
        self.assertEqual(qa.manifest_globals(self.manifest), "global")
        with open(self.manifest, "w") as f:
            json.dump({"globals": "global", "partitions": [{"name": "P"}]}, f)
        self.assertEqual(qa.manifest_globals(self.manifest), "global")
        self.assertNotIn("kind", qa.read_manifest(self.manifest)["P"])

    def test_other_globals_values_are_refused_naming_the_rollback_tag(self):
        for body in ({"source": {"globals": "split"}}, {"source": {"globals": "both"}}, {"source": {"globals": None}}, {"source": {}}, {"globals": "own"},
                     {"source": {"globals": "Global"}}):
            with open(self.manifest, "w") as f:
                json.dump(dict(body, partitions=[]), f)
            with self.assertRaises(ValueError, msg=body) as cm:
                qa.manifest_globals(self.manifest)
            self.assertIn("pre-global-only-", str(cm.exception))

    def test_a_loader_manifest_has_no_globals_to_check(self):
        for body in ({"partitions": []}, {"source": "s3://x/", "partitions": []}):
            with open(self.manifest, "w") as f:
                json.dump(body, f)
            self.assertIsNone(qa.manifest_globals(self.manifest))

    def test_a_release_manifest_with_another_globals_value_fails_the_layout(self):
        auth, opn_cls = self.global_release(globals_field="both")
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        self.assertEqual([(c, s) for c, s, _ in self.layout(rep) if s == qa.FAIL], [("layout", qa.FAIL)])
        self.assertIn("pre-global-only-", self.layout(rep)[0][2])
        self.assertEqual(rep.exit_code(), 1)

    def test_a_global_partition_is_not_a_study_partition_and_both_serve_it(self):
        auth, opn_cls = self.global_release("global")
        with serve(auth) as hpds, serve(opn_cls) as opn, serve(auth) as api, serve(FakeDict) as dic:
            rep = self.run_qa(hpds, opn, api, dic)
        self.assertEqual(self.failing(rep), set())
        self.assertEqual([(c, s) for c, s, _ in self.layout(rep)], [("layout", qa.PASS)])
        for check in ("union", "open.consents", "api.same", "dict.consent", "dict.study_paths", "dict.global_paths"):
            cases = [r["case"] for r in rep.results if r["check"] == check]
            self.assertTrue(cases and not any("global" in c for c in cases), (check, cases))
        # the global partition is in the authorized expected set: its patients, observations and concepts are counted through its own name
        for check in ("partition.patients", "partition.observations"):
            self.assertIn(("global", qa.PASS), {(r["case"], r["status"]) for r in rep.results if r["check"] == check})
        self.assertTrue(any(r["check"] == "concept.sample" and r["case"].startswith("global patients") and r["status"] == qa.PASS for r in rep.results))
        none = [r for r in rep.results if r["check"] == "open.none" and r["case"].startswith("no consents, no clause")]
        self.assertEqual([r["status"] for r in none], [qa.PASS])
        self.assertEqual(none[0]["expected"], 7)  # the study partitions' 6 patients and patient 7, who only the global partition holds
        served = [r for r in rep.results if r["check"] == "global.served"]
        self.assertTrue(served and all(r["status"] == qa.PASS for r in served), served)
        self.assertEqual({"open", "authorized"}, {r["case"].split()[1] for r in served})

    def test_the_underscore_global_name_is_accepted_end_to_end(self):
        auth, opn_cls = self.global_release("_global")
        with serve(auth) as hpds, serve(opn_cls) as opn, serve(auth) as api, serve(FakeDict) as dic:
            rep = self.run_qa(hpds, opn, api, dic)
        self.assertEqual(self.failing(rep), set())
        self.assertEqual([(c, s) for c, s, _ in self.layout(rep)], [("layout", qa.PASS)])
        self.assertIn(("_global", qa.PASS), {(r["case"], r["status"]) for r in rep.results if r["check"] == "partition.patients"})
        served = {r["case"].split()[1] for r in rep.results if r["check"] == "global.served" and r["status"] == qa.PASS}
        self.assertEqual(served, {"open", "authorized"})
        self.assertTrue(all(r["case"].startswith("_global ") for r in rep.results if r["check"] == "global.served"))

    def test_an_underscore_global_without_a_kind_is_never_a_study_partition(self):
        for name in ("global", "_global"):
            auth, opn_cls = self.global_release(name, kind=False)
            with serve(auth) as hpds, serve(opn_cls) as opn:
                rep = self.run_qa(hpds, opn)
            self.assertEqual(self.failing(rep), set(), name)
            self.assertFalse([r for r in rep.results if r["check"] in ("union", "open.consents") and name in r["case"]])
            self.assertIn("global.served", {r["check"] for r in rep.results})
        self.assertTrue(qa.is_global("_global", []))
        self.assertTrue(qa.is_global("global", []))
        self.assertFalse(qa.is_global("Global", []))
        self.assertFalse(qa.is_global("phs000000.c1", []))

    def test_refused_names_fail_the_layout(self):
        for bad in ("Global", "_GLOBAL", "__global", "_phs000000.c1"):
            auth, opn_cls = self.global_release("global", extra_parts=[{"name": bad, "patients": 1, "observations": 2}])
            with serve(auth) as hpds, serve(opn_cls) as opn:
                rep = self.run_qa(hpds, opn)
            fails = [(c, d) for c, s, d in self.layout(rep) if s == qa.FAIL]
            self.assertEqual([c for c, _ in fails], [bad], bad)
            self.assertEqual(rep.exit_code(), 1)

    def test_a_kind_and_name_that_disagree_fail_the_layout(self):
        auth, opn_cls = self.global_release("global")
        with open(self.manifest) as f:
            data = json.load(f)
        for p in data["partitions"]:
            p["kind"] = "study" if p["name"] == "global" else p["kind"]
        with open(self.manifest, "w") as f:
            json.dump(data, f)
        with serve(auth) as hpds:
            rep = self.run_qa(hpds)
        self.assertEqual([c for c, s, _ in self.layout(rep) if s == qa.FAIL], ["global"])
        auth, opn_cls = self.global_release("global")
        with open(self.manifest) as f:
            data = json.load(f)
        for p in data["partitions"]:
            if p["name"] == "phs999999.c1":
                p["kind"] = "global"
        with open(self.manifest, "w") as f:
            json.dump(data, f)
        with serve(auth) as hpds:
            rep = self.run_qa(hpds)
        self.assertIn("phs999999.c1", [c for c, s, _ in self.layout(rep) if s == qa.FAIL])
        self.assertFalse([r for r in rep.results if r["check"] in ("union", "open.consents") and "phs999999.c1" in r["case"]])  # not counted as a study either

    def test_both_global_names_fail_the_layout(self):
        data = dict(DATA, _global={CONSENTS: EVERYONE})
        auth, opn_cls = self.global_release("global", data=data)
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        fails = [d for c, s, d in self.layout(rep) if s == qa.FAIL]
        self.assertEqual(len(fails), 1)
        self.assertIn("two global partitions (_global, global)", fails[0])
        self.assertEqual(rep.exit_code(), 1)

    def test_no_global_partition_fails_the_layout(self):
        data = {p: v for p, v in DATA.items() if p != "global"}
        write_store(os.path.join(self.tmp.name, "nostore"), data)
        self.store = os.path.join(self.tmp.name, "nostore")
        self.write_manifest({p: {"patients": len(set().union(*c.values())), "observations": sum(len(s) for s in c.values()) * OBS} for p, c in data.items()})
        with serve(variant(Fake, data=data)) as hpds, serve(variant(Fake, data=data, require_filter=False)) as opn:
            rep = self.run_qa(hpds, opn)
        self.assertEqual([(c, s, d) for c, s, d in self.layout(rep)], [("layout", qa.FAIL, "no global partition: the global layout requires one")])
        self.assertEqual(rep.exit_code(), 1)

    def test_a_global_partition_in_a_manifest_but_not_in_the_store_fails(self):
        auth, opn_cls = self.global_release("global")
        shutil.rmtree(os.path.join(self.store, "global"))
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        self.assertEqual([(c, s) for c, s, _ in self.layout(rep)], [("layout", qa.FAIL)])
        self.assertIn("not in the store", self.layout(rep)[0][2])

    def test_a_global_partition_the_authorized_hpds_does_not_serve_fails(self):
        auth, opn_cls = self.global_release("global")
        studies = {p: v for p, v in auth.data.items() if p != "global"}
        with serve(variant(Fake, data=studies)) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        failed = {(r["check"], r["case"].split()[1] if r["check"] == "global.served" else r["case"]) for r in rep.results if r["status"] == qa.FAIL}
        self.assertIn(("global.served", "authorized"), failed)
        self.assertIn(("partition.patients", "global"), failed)
        self.assertNotIn(("global.served", "open"), failed)

    def test_a_missing_open_hpds_skips_the_open_side_only(self):
        auth, _ = self.global_release("global")
        with serve(auth) as hpds:
            rep = self.run_qa(hpds)
        rows = {r["case"].split()[1] if " " in r["case"] else r["case"]: r["status"] for r in rep.results if r["check"] == "global.served"}
        self.assertEqual(rows, {"open": qa.SKIP, "authorized": qa.PASS})

    def test_a_study_count_that_differs_from_the_manifest_is_a_failure(self):
        auth, opn_cls = self.global_release("global")
        with open(self.manifest) as f:
            data = json.load(f)
        for p in data["partitions"]:
            if p["name"] == "phs000000.c1":
                p["patients"] += 1
        with open(self.manifest, "w") as f:
            json.dump(data, f)
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        bad = [r for r in rep.results if r["status"] == qa.FAIL]
        self.assertEqual([(r["check"], r["case"]) for r in bad], [("partition.patients", "phs000000.c1")])

    def test_an_open_hpds_that_lacks_the_global_partition_fails_the_no_consents_count(self):
        auth, _ = self.global_release("global")
        studies = {p: v for p, v in auth.data.items() if p != "global"}
        with serve(auth) as hpds, serve(variant(Fake, data=studies, require_filter=False)) as opn:
            rep = self.run_qa(hpds, opn)
        self.assertIn(("open.none", "no consents, no clause = all partitions"), {(r["check"], r["case"]) for r in rep.results if r["status"] == qa.FAIL})

    def test_without_study_patients_in_the_manifest_partition_patients_is_inconclusive(self):
        auth, opn_cls = self.global_release("global")
        with open(self.manifest) as f:
            data = json.load(f)
        for p in data["partitions"]:
            if p["name"] != "global":
                del p["patients"]
        with open(self.manifest, "w") as f:
            json.dump(data, f)
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        rows = [r for r in rep.results if r["check"] == "partition.patients" and r["case"] != "global"]
        self.assertTrue(rows and all(r["status"] == qa.INCONCLUSIVE for r in rows), rows)
        self.assertEqual(self.failing(rep), set())

    def test_a_global_partition_without_columnmeta_is_inconclusive(self):
        auth, opn_cls = self.global_release("global")
        os.remove(os.path.join(self.store, "global", "columnMeta.csv"))
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        served = [r for r in rep.results if r["check"] == "global.served"]
        self.assertEqual([(r["case"], r["status"]) for r in served], [("global", qa.INCONCLUSIVE)])

    def test_a_study_partition_without_columnmeta_still_checks_the_authorized_global_side(self):
        auth, opn_cls = self.global_release("global")
        os.remove(os.path.join(self.store, "phs999999.c1", "columnMeta.csv"))
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        served = {r["case"].split()[1]: r["status"] for r in rep.results if r["check"] == "global.served"}
        self.assertEqual(served, {"open": qa.PASS, "authorized": qa.PASS})
        self.assertNotIn("global.served", self.failing(rep))

    def test_with_no_sample_the_global_check_is_skipped_and_not_unbounded(self):
        auth, opn_cls = self.global_release("global")
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn, extra=["--sample", "0"])
        served = [(r["case"], r["status"]) for r in rep.results if r["check"] == "global.served"]
        self.assertEqual(served, [("global", qa.SKIP)])

    # global.studies_consents: the root \_studies_consents\ of the global partition is what the open landing total shows

    def studies_consents(self, rep):
        return [r for r in rep.results if r["check"] == "global.studies_consents"]

    def global_data(self, **changes):
        """DATA with the global partition's concepts changed: {concept: patients} entries replace, a None value removes the concept."""
        g = dict(DATA["global"])
        for path, pats in changes.items():
            path = {"root": ROOT, "consents": CONSENTS, "subject": SOURCE_IDS, "sample": SAMPLE_IDS}.get(path, path)
            if pats is None:
                g.pop(path, None)
            else:
                g[path] = pats
        return dict(DATA, **{"global": g})

    def test_a_release_with_the_root_passes_every_case_of_the_check(self):
        auth, opn_cls = self.global_release("global")
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        rows = self.studies_consents(rep)
        self.assertEqual({r["status"] for r in rows}, {qa.PASS}, rows)
        cases = [r["case"] for r in rows]
        for concept in (ROOT, CONSENTS, SOURCE_IDS, SAMPLE_IDS):
            self.assertIn(f"global has {concept}", cases)
        self.assertTrue(any(c.startswith("global study levels <= root (3 concepts)") for c in cases), cases)
        counts = [r for r in rows if "count" in r["case"] or "open total" in r["case"]]
        self.assertEqual(len(counts), 4, [r["case"] for r in counts])  # authorized, open no consents, open total, the manifest's patients
        self.assertTrue(all(r["expected"] == 7 and r["got"] == 7 for r in counts), counts)
        self.assertEqual(self.failing(rep), set())

    def test_a_global_partition_without_the_root_fails_naming_it_and_nothing_else_of_the_check(self):
        auth, opn_cls = self.global_release("global", data=self.global_data(root=None))
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        bad = [r for r in self.studies_consents(rep) if r["status"] == qa.FAIL]
        self.assertEqual([r["case"] for r in bad], [f"global has {ROOT}"])
        self.assertEqual(bad[0]["detail"], f"missing root {ROOT}: the open UI total would be 0")
        self.assertEqual({r["status"] for r in self.studies_consents(rep) if r not in bad}, {qa.PASS, qa.SKIP})
        self.assertEqual({r["case"] for r in self.studies_consents(rep) if r["status"] == qa.SKIP}, {"global root count", "global study levels"})
        self.assertEqual(rep.exit_code(), 1)

    def test_a_root_that_counts_no_patient_fails(self):
        auth, opn_cls = self.global_release("global", data=self.global_data(root=set()))
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        bad = {r["case"]: (r["expected"], r["got"]) for r in self.studies_consents(rep) if r["status"] == qa.FAIL}
        self.assertEqual(bad.get("global root count, authorized HPDS"), ("> 0", 0), bad)
        self.assertEqual(rep.exit_code(), 1)

    def test_each_of_the_other_concepts_missing_is_a_failure_naming_it(self):
        for key, path in (("consents", CONSENTS), ("subject", SOURCE_IDS), ("sample", SAMPLE_IDS)):
            auth, opn_cls = self.global_release("global", data=self.global_data(**{key: None}))
            with serve(auth) as hpds, serve(opn_cls) as opn:
                rep = self.run_qa(hpds, opn)
            bad = [r for r in self.studies_consents(rep) if r["status"] == qa.FAIL]
            self.assertEqual([r["case"] for r in bad], [f"global has {path}"], key)
            self.assertIn(path, bad[0]["detail"])

    def test_root_counts_that_disagree_fail_each_source_on_its_own(self):
        data = self.global_data(root={1, 2, 3, 4, 5, 6})  # the root lacks patient 7, who every other concept of the global partition has
        auth, _ = self.global_release("global", data=data)
        smaller = variant(Fake, data=self.global_data(root={1, 2, 3}), require_filter=False)  # an open HPDS that counts the root for 3 patients
        with serve(auth) as hpds, serve(smaller) as opn:
            rep = self.run_qa(hpds, opn)
        bad = {r["case"]: (r["expected"], r["got"]) for r in self.studies_consents(rep) if r["status"] == qa.FAIL}
        self.assertEqual(bad, {"global root count, open HPDS no consents": (6, 3), "global open total (no consents, no clause) = root count": (6, 7),
                               "global root count = manifest.json patients": (7, 6)})
        self.assertEqual(rep.exit_code(), 1)

    def test_the_open_total_of_a_root_that_lacks_patients_fails(self):
        data = self.global_data(root={1, 2, 3, 4, 5, 6})
        auth, opn_cls = self.global_release("global", data=data)
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        bad = [(r["case"], r["expected"], r["got"]) for r in self.studies_consents(rep) if r["status"] == qa.FAIL]
        self.assertEqual(bad, [("global open total (no consents, no clause) = root count", 6, 7), ("global root count = manifest.json patients", 7, 6)])

    def test_the_manifests_global_patients_must_match_the_root_count(self):
        auth, opn_cls = self.global_release("global")
        with open(self.manifest) as f:
            data = json.load(f)
        for p in data["partitions"]:
            if p["name"] == "global":
                p["patients"] = 8
        with open(self.manifest, "w") as f:
            json.dump(data, f)
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        bad = [(r["case"], r["expected"], r["got"]) for r in self.studies_consents(rep) if r["status"] == qa.FAIL]
        self.assertEqual(bad, [("global root count = manifest.json patients", 8, 7)])

    def test_a_study_level_that_counts_more_than_the_root_fails_with_its_path(self):
        over = ROOT + STUDY_B + "\\"
        data = self.global_data(**{over: {1, 2, 3, 4, 5, 6, 7, 8}})  # eight patients under a root of seven
        auth, opn_cls = self.global_release("global", data=data)
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        bad = [r for r in self.studies_consents(rep) if r["status"] == qa.FAIL and "study levels" in r["case"]]
        self.assertEqual(len(bad), 1)
        self.assertIn(over, bad[0]["detail"])
        self.assertIn("1 of 3", bad[0]["detail"])

    def test_the_root_is_counted_over_every_partition_even_when_max_partitions_cuts_the_others(self):
        calls = []

        class Spy(Fake):
            def answer(self, body):
                q = body.get("query") or {}
                clause = q.get("phenotypicClause") or {}
                calls.append((clause.get("conceptPath"), [c["value"] for c in q.get("userConsents") or []]))
                return super().answer(body)

        auth, opn_cls = self.global_release("global")
        with serve(variant(Spy, data=auth.data)) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn, extra=["--max-partitions", "1"])
        roots = [c for path, c in calls if path == ROOT]
        self.assertIn(["phs000000.c1", "phs000000.c2", "phs999999.c1", "global"], roots)
        self.assertEqual(self.failing(rep), set())

    def test_without_an_open_hpds_the_open_cases_are_skipped_and_the_authorized_one_counts(self):
        auth, _ = self.global_release("global")
        with serve(auth) as hpds:
            rep = self.run_qa(hpds)
        rows = {r["case"]: r["status"] for r in self.studies_consents(rep)}
        self.assertEqual(rows["global root count, authorized HPDS"], qa.PASS)
        self.assertEqual(rows["global root count, open HPDS"], qa.SKIP)
        self.assertNotIn(qa.FAIL, rows.values())

    def test_a_global_partition_without_columnmeta_is_inconclusive_for_this_check_too(self):
        auth, opn_cls = self.global_release("global")
        os.remove(os.path.join(self.store, "global", "columnMeta.csv"))
        with serve(auth) as hpds, serve(opn_cls) as opn:
            rep = self.run_qa(hpds, opn)
        self.assertEqual([(r["case"], r["status"]) for r in self.studies_consents(rep)], [("global", qa.INCONCLUSIVE)])

    def test_the_checks_do_not_move_the_random_sampling_of_the_others(self):
        draws = []

        class Recording(qa.random.Random):
            def sample(self, population, k, **kw):
                out = super().sample(population, k, **kw)
                draws.append((list(population), k, out))
                return out

        mine = ("global.studies_consents", "api.open")

        def run_once(patched):
            auth, opn_cls = self.global_release("global")
            del draws[:]
            with serve(auth) as hpds, serve(opn_cls) as opn, serve(variant(Fake, data=auth.data)) as api, serve(FakeDict) as dic, \
                    mock.patch.object(qa.random, "Random", Recording):
                if patched:
                    with mock.patch.object(qa, "check_studies_consents", lambda *a, **k: None), mock.patch.object(qa, "check_open_route", lambda *a, **k: None), \
                            mock.patch.object(qa, "check_open_dictionary", lambda *a, **k: None):
                        rep = self.run_qa(hpds, opn, api, dic, extra=["--sample", "2", "--union-pairs", "2"])
                else:
                    rep = self.run_qa(hpds, opn, api, dic, extra=["--sample", "2", "--union-pairs", "2"])
            return list(draws), [(r["check"], r["case"], r["status"]) for r in rep.results if r["check"] not in mine], rep

        without = run_once(True)
        with_check = run_once(False)
        self.assertTrue(without[0])
        self.assertEqual(with_check[0], without[0])  # the same draws, in the same order, with the same results
        self.assertEqual(with_check[1], without[1])  # and so the same sampled cases
        self.assertFalse(any(r[0] in mine for r in without[1]))
        self.assertTrue([r for r in with_check[2].results if r["check"] == "api.open"])  # and the unpatched run did run it
        self.assertFalse([r for r in without[2].results if r["check"] == "api.open"])

    def test_the_open_route_check_does_not_touch_the_generator_it_is_given_a_sample_from(self):
        auth, opn_cls = self.global_release("global")
        rng = qa.random.Random(1)
        sample = qa.sample_concepts(["phs000000.c1", "phs999999.c1"], qa.read_store(self.store), 2, rng)
        state = rng.getstate()
        with serve(auth) as hpds, serve(opn_cls) as opn, serve(variant(Fake, data=auth.data)) as api, serve(FakeDict) as dic, \
                mock.patch.object(qa.random, "Random", side_effect=AssertionError("no generator is made")), \
                mock.patch.object(qa.random, "sample", side_effect=AssertionError("the module-level generator is not used")), \
                mock.patch.object(qa.random, "shuffle", side_effect=AssertionError("the module-level generator is not used")), \
                mock.patch.object(qa.random, "choice", side_effect=AssertionError("the module-level generator is not used")):
            rep = qa.Report()
            qa.check_open_route(rep, qa.Client(opn), qa.api_client(api, "u"), sample, 10)
            qa.check_open_dictionary(rep, dic, {STUDY_A, STUDY_B})
        self.assertEqual(rng.getstate(), state)
        self.assertEqual({r["status"] for r in rep.results}, {qa.PASS})
        self.assertEqual(len(rep.results), 1 + len(qa.explorer_concepts(sample)) + 2)  # the landing case, the concepts of the sample, the two dictionary cases

    def test_a_release_without_a_global_partition_has_no_such_check(self):
        data = {p: v for p, v in DATA.items() if p != "global"}
        write_store(os.path.join(self.tmp.name, "nostore"), data)
        self.store = os.path.join(self.tmp.name, "nostore")
        self.write_manifest({p: {"patients": len(set().union(*c.values())), "observations": sum(len(s) for s in c.values()) * OBS} for p, c in data.items()})
        with serve(variant(Fake, data=data)) as hpds:
            rep = self.run_qa(hpds)
        self.assertEqual(self.studies_consents(rep), [])

    # api.open: the website's open requests through the query-service, against the open HPDS

    def open_rows(self, rep, check="api.open"):
        return [r for r in rep.results if r["check"] == check]

    def run_open(self, api_cls=None, opn_cls=None, dic=False, extra=(), data=None):
        """qa with the authorized and open HPDS and an API of the given class (default: an API that agrees); the report."""
        auth, opn_default = self.global_release("global", data=data)
        api_cls = api_cls or variant(Fake, data=auth.data)
        with serve(auth) as hpds, serve(opn_cls or opn_default) as opn, serve(api_cls) as api, serve(dic or FakeDict) as dic_url:
            return self.run_qa(hpds, opn, api, dic_url if dic is not False else None, extra=list(extra))

    def sampled(self, rep):
        """The concepts of the sample, in the order the other checks used them (first five, each once)."""
        seen = []
        for r in rep.results:
            if r["check"] == "concept.sample" and " patients " in r["case"]:
                path = r["case"].split(" patients ", 1)[1]
                if path not in seen:
                    seen.append(path)
        return seen[:5]

    def test_the_open_route_passes_with_the_obfuscated_counts_of_the_service(self):
        for style, kw in (("<", {}), ("N +-V", {"threshold": 5}), ("integer", {"open_style": "exact"})):
            auth, opn_cls = self.global_release("global")
            with serve(auth) as hpds, serve(opn_cls) as opn, serve(variant(Fake, data=auth.data, **kw)) as api:
                rep = self.run_qa(hpds, opn, api, extra=["--obfuscation-threshold", str(kw.get("threshold", 10))])
            rows = self.open_rows(rep)
            self.assertEqual({r["status"] for r in rows if r["case"] != "dictionary"}, {qa.PASS}, (style, rows))
            self.assertEqual([r["case"] for r in rows if r["case"] != "dictionary"],
                             ["landing"] + ["explorer " + c for c in self.sampled(rep)], style)  # the first five of the sample, in its order
            self.assertEqual(len(rows) - 1, 6, style)
            self.assertEqual(self.failing(rep), set(), style)

    def test_the_obfuscated_landing_total_is_the_open_hpdss_count_within_its_band(self):
        rep = self.run_open(variant(Fake, threshold=5), extra=["--obfuscation-threshold", "5"])
        landing = [r for r in self.open_rows(rep) if r["case"] == "landing"][0]
        self.assertEqual((landing["status"], landing["expected"], landing["got"]), (qa.PASS, 7, 8))  # 7 patients, answered "8 ±5"

    def test_a_missing_root_fails_every_case_with_the_reason_the_ui_would_show_zero(self):
        rep = self.run_open(data=self.global_data(root=None))
        rows = self.open_rows(rep)
        self.assertEqual({r["status"] for r in rows if r["case"] != "dictionary"}, {qa.FAIL})
        for r in rows:
            if r["case"] != "dictionary":
                self.assertTrue(r["detail"].startswith(f"missing root {ROOT}: the UI would show 0"), r["detail"])
        self.assertEqual([r["case"] for r in rows if r["case"] != "dictionary"][0], "landing")
        self.assertEqual(self.failing(rep) - {"api.open"}, {"global.studies_consents"})

    def test_an_answer_out_of_its_band_fails_and_names_the_counts(self):
        rep = self.run_open(variant(Fake, threshold=5, open_shift=20), extra=["--obfuscation-threshold", "5"])  # 27 for 7 patients
        landing = [r for r in self.open_rows(rep) if r["case"] == "landing"][0]
        self.assertEqual(landing["status"], qa.FAIL)
        self.assertIn("answered 28 ±5, the open HPDS counts 7", landing["detail"])
        rep = self.run_open(variant(Fake, open_style="exact", open_shift=1))
        self.assertEqual([r["status"] for r in self.open_rows(rep) if r["case"] == "landing"], [qa.FAIL])

    def test_a_below_threshold_answer_is_right_only_when_the_count_is_below_it(self):
        rep = self.run_open(variant(Fake, open_style="below", threshold=5), extra=["--obfuscation-threshold", "5"])  # 7 patients are not below 5
        landing = [r for r in self.open_rows(rep) if r["case"] == "landing"][0]
        self.assertEqual(landing["status"], qa.FAIL)
        self.assertIn("answered < 5, the open HPDS counts 7", landing["detail"])
        rep = self.run_open(variant(Fake, open_style="below", threshold=20), extra=["--obfuscation-threshold", "5"])  # < 20 where 5 is configured
        landing = [r for r in self.open_rows(rep) if r["case"] == "landing"][0]
        self.assertEqual(landing["status"], qa.FAIL)
        self.assertIn("threshold is 5", landing["detail"])

    def test_one_explorer_concept_out_of_its_band_fails_alone(self):
        rep = self.run_open(variant(Fake, open_style="exact", open_shift_for={V1: 3}))
        bad = [r["case"] for r in self.open_rows(rep) if r["status"] == qa.FAIL]
        self.assertEqual(bad, ["explorer " + V1])
        self.assertIn(V1, bad[0])

    def test_a_value_that_is_no_count_fails_naming_its_shape_and_never_showing_it(self):
        auth, opn_cls = self.global_release("global")
        for style, shape in (("junk", "a string of 16 characters"), ("list", "a list")):
            with serve(auth) as hpds, serve(opn_cls) as opn, serve(variant(Fake, data=auth.data, open_style=style, threshold=5)) as api:
                rep = self.run_qa(hpds, opn, api, extra=["--obfuscation-threshold", "5"])
            landing = [r for r in self.open_rows(rep) if r["case"] == "landing"][0]
            self.assertEqual(landing["status"], qa.FAIL, style)
            self.assertIn("a string of 16 characters" if style == "junk" else "a list", landing["detail"])
            self.assertFalse(any("SECRET" in str(v) for r in rep.results for v in r.values()), style)

    def test_an_unknown_route_fails_with_its_status_and_the_body_size_only(self):
        rep = self.run_open(variant(Fake, open_status=404))
        landing = [r for r in self.open_rows(rep) if r["case"] == "landing"][0]
        self.assertEqual(landing["status"], qa.FAIL)
        self.assertEqual(landing["detail"], "HTTP 404, no count (body 13 bytes)")

    def test_without_the_api_or_the_open_hpds_the_open_route_is_skipped_with_the_reason(self):
        auth, opn_cls = self.global_release("global")
        with serve(auth) as hpds, serve(opn_cls) as opn, serve(variant(Fake, data=auth.data)) as api:
            rep = self.run_qa(hpds, opn)
            rows = {r["case"]: (r["status"], r["detail"]) for r in self.open_rows(rep)}
            self.assertEqual(rows["landing"], (qa.SKIP, "no query-service (--api)"))
            self.assertEqual(rows["explorer"], (qa.SKIP, "no query-service (--api)"))
            self.assertNotIn("dictionary", rows)  # the dictionary half belongs to the check that has the API and the open HPDS
            self.assertFalse(self.failing(rep))
            rep = self.run_qa(hpds, opn, api)
            self.assertEqual({r["case"]: r["status"] for r in self.open_rows(rep)}["dictionary"], qa.SKIP)  # all there, no --dict
            rep = self.run_qa(hpds, None, api)
            rows = {r["case"]: (r["status"], r["detail"]) for r in self.open_rows(rep)}
            self.assertEqual(rows["landing"][0], qa.SKIP)
            self.assertIn("--open", rows["landing"][1])
            self.assertFalse(self.failing(rep))
            rep = self.run_qa(hpds, None, None, extra=["--require", "api"])  # the existing rule: a required target that is not there
        self.assertEqual(rep.exit_code(), 2)
        self.assertTrue([r for r in rep.results if r["check"] == "setup" and r["case"] == "api"])

    def test_no_sampled_concept_skips_the_explorer_only(self):
        rep = self.run_open(extra=["--sample", "0"])
        rows = {r["case"]: r["status"] for r in self.open_rows(rep)}
        self.assertEqual(rows["landing"], qa.PASS)
        self.assertEqual(rows["explorer"], qa.SKIP)

    def test_the_dictionary_calls_of_the_landing_page(self):
        rep = self.run_open(dic=FakeDict)
        rows = {r["case"]: r for r in self.open_rows(rep)}
        self.assertEqual(rows["dictionary concepts"]["status"], qa.PASS)
        self.assertEqual((rows["dictionary studies"]["status"], rows["dictionary studies"]["got"]), (qa.PASS, 2))
        self.assertEqual(rows["dictionary studies"]["detail"], "2 dataset_id entries, 2 studies in the partitions")
        self.assertEqual(self.failing(rep), set())
        for cls, case, text in ((variant(FakeDict, category=""), "dictionary studies", "no dataset_id facet category"),
                                (variant(FakeDict, category="other"), "dictionary studies", "the landing page would show 0 studies"),
                                (variant(FakeDict, studies=()), "dictionary studies", "has no entry: the landing page would show 0 studies"),
                                (variant(FakeDict, empty=True), "dictionary concepts", "no concept")):
            rep = self.run_open(dic=cls)
            bad = [r for r in self.open_rows(rep) if r["status"] == qa.FAIL]
            self.assertEqual([r["case"] for r in bad], [case], case)
            self.assertIn(text, bad[0]["detail"])

    def test_a_real_dictionary_with_other_studies_than_the_release_is_a_pass_that_names_the_difference(self):
        # studies the release does not have, harmonized datasets, a study without a partition here: PASS, never INCONCLUSIVE
        extra = ("phs123456", "study-x", "study-y", "study-z", "DCC Harmonized data set")
        rep = self.run_open(dic=variant(FakeDict, studies=(STUDY_A,) + extra))
        row = [r for r in self.open_rows(rep) if r["case"] == "dictionary studies"][0]
        self.assertEqual(row["status"], qa.PASS)
        self.assertEqual(row["detail"], "6 dataset_id entries, 2 studies in the partitions; 5 only in the dictionary (DCC Harmonized data set, phs123456, study-x, ...); "
                                        "1 only in the partitions (phs999999)")
        self.assertNotIn(qa.INCONCLUSIVE, {r["status"] for r in self.open_rows(rep)})
        self.assertEqual(self.failing(rep), set())

    def test_with_a_synthetic_truth_the_number_of_entries_must_equal_the_number_of_studies(self):
        for studies, status in (((STUDY_A, STUDY_B), qa.PASS), ((STUDY_A, STUDY_B, "phs123456"), qa.FAIL), ((STUDY_A,), qa.FAIL)):
            with serve(variant(FakeDict, studies=studies)) as dic:
                rep = qa.Report()
                qa.check_open_dictionary(rep, dic, {STUDY_A, STUDY_B}, exact=True)
            row = [r for r in rep.results if r["case"] == "dictionary studies"][0]
            self.assertEqual((row["status"], row["expected"], row["got"]), (status, 2, len(studies)), studies)

    def test_a_dictionary_only_run_adds_no_dictionary_row_and_no_inconclusive(self):
        auth, _ = self.global_release("global")
        with serve(auth) as hpds, serve(FakeDict) as dic:
            rep = self.run_qa(hpds, None, None, dic)
        self.assertEqual({r["case"]: r["status"] for r in self.open_rows(rep)}, {"landing": qa.SKIP, "explorer": qa.SKIP})
        self.assertNotIn(qa.INCONCLUSIVE, {r["status"] for r in rep.results if r["check"] != "stigvar.open"})

    def test_a_band_that_is_not_the_threshold_fails(self):
        auth, opn_cls = self.global_release("global")
        with serve(auth) as hpds, serve(opn_cls) as opn, serve(variant(Fake, data=auth.data, threshold=5)) as api:
            rep = self.run_qa(hpds, opn, api, extra=["--obfuscation-threshold", "10"])  # the service says "±5", the stack is configured for 10
        landing = [r for r in self.open_rows(rep) if r["case"] == "landing"][0]
        self.assertEqual(landing["status"], qa.FAIL)
        self.assertIn("band of ±5, the obfuscation threshold is 10", landing["detail"])

    def test_the_route_and_headers_are_the_ones_the_website_and_the_gateway_use(self):
        seen = []
        auth, opn_cls = self.global_release("global")
        with serve(auth) as hpds, serve(opn_cls) as opn, serve(variant(Fake, data=auth.data, seen=seen)) as api:
            self.run_qa(hpds, opn, api)
        paths = [p for p, _, _ in seen]
        self.assertIn("/hpds/auth/query/sync", paths)  # api.same: the unversioned route of the query-service
        self.assertFalse([p for p in paths if "/v3/" in p])
        self.assertEqual(paths.count("/hpds/open/query/sync"), 6)
        path, headers, body = [x for x in seen if x[0] == "/hpds/open/query/sync"][0]
        self.assertEqual(headers["X-User-Id"], "OPEN_ACCESS:127.0.0.1")
        self.assertEqual(headers["X-Picsure-Access-Type"], "open")
        self.assertEqual(headers["X-Client-Type"], "FRONTEND")
        self.assertEqual(body, {"query": {"select": [], "authorizationFilters": [], "phenotypicClause": None, "genomicFilters": [], "expectedResultType": "CROSS_COUNT",
                                          "picsureId": None, "id": None}})
        explorer = [b for p, _, b in seen if p == "/hpds/open/query/sync"][1]["query"]["phenotypicClause"]
        self.assertEqual(explorer["operator"], "AND")
        self.assertEqual(explorer["phenotypicClauses"][0]["phenotypicFilterType"], "REQUIRED")
        self.assertIn(explorer["phenotypicClauses"][0]["conceptPath"], self.sampled_all())

    def sampled_all(self):
        return {c for p in DATA.values() for c in p}

    def test_the_query_service_path_is_the_unversioned_authorized_route_everywhere(self):
        import compare
        spec, _ = qa.frontend_request("authorized-count")
        self.assertEqual((qa.API_QUERY_PATH, compare.API_QUERY_PATH, spec["route"]), ("/hpds/auth/query/sync",) * 3)
        self.assertEqual(qa.api_client("http://x", "u").path, "/hpds/auth/query/sync")
        self.assertEqual(compare.Api("http://x").path, "/hpds/auth/query/sync")

    def test_exit_codes(self):
        rep = qa.Report()
        self.assertEqual(rep.exit_code(), 0)
        rep.add("x", "y", qa.SKIP)
        self.assertEqual(rep.exit_code(), 0)
        rep.add("x", "y", qa.INCONCLUSIVE)
        self.assertEqual(rep.exit_code(), 2)
        rep.add("x", "y", qa.FAIL)
        self.assertEqual(rep.exit_code(), 1)


class CountParserTest(unittest.TestCase):
    def test_the_three_shapes_of_a_count(self):
        for value, want in ((7, ("exact", 7)), (0, ("exact", 0)), ("42", ("exact", 42)), ("75 ±10", ("band", 75, 10)), ("75±10", ("band", 75, 10)),
                            ("1,234 ±10", ("band", 1234, 10)), ("< 10", ("below", 10)), ("<10", ("below", 10)), (" < 20 ", ("below", 20))):
            self.assertEqual(qa.parse_count(value), want, value)

    def test_anything_else_is_not_a_count(self):
        for value in (None, True, False, -1, 1.5, "", "many", "75 ±", "± 10", "75 +- 10", "< ten", "<= 10", "1,23 ±10", [], {}, ["7"], {"a": 1}, "7 patients"):
            self.assertIsNone(qa.parse_count(value), repr(value))

    def test_judging_a_count_against_the_open_hpds(self):
        j = qa.judge_count
        self.assertTrue(j(("exact", 72), 72, 10)[0])
        self.assertFalse(j(("exact", 73), 72, 10)[0])
        self.assertTrue(j(("band", 75, 10), 72, 10)[0])
        self.assertFalse(j(("band", 75, 5), 72, 10)[0])  # a band that is not the threshold
        self.assertTrue(j(("band", 82, 10), 72, 10)[0])  # exactly V away
        self.assertFalse(j(("band", 83, 10), 72, 10)[0])
        self.assertTrue(j(("band", 62, 10), 72, 10)[0])
        self.assertFalse(j(("band", 61, 10), 72, 10)[0])
        self.assertTrue(j(("below", 10), 9, 10)[0])
        self.assertTrue(j(("below", 10), 0, 10)[0])
        self.assertFalse(j(("below", 10), 10, 10)[0])  # a count at the threshold is not below it
        self.assertFalse(j(("below", 10), 72, 10)[0])
        self.assertFalse(j(("below", 20), 9, 10)[0])  # the threshold is not the configured one

    def test_the_shape_of_a_value_is_named_without_showing_it(self):
        self.assertEqual(qa.shape("secret"), "a string of 6 characters")
        self.assertEqual(qa.shape([1]), "a list")
        self.assertEqual(qa.shape({"a": 1}), "a dict")

    def test_reading_the_root_from_an_answer(self):
        root = "\\_studies_consents\\"
        self.assertEqual(qa.root_count(200, json.dumps({root: "75 ±10"})), (("band", 75, 10), None))
        self.assertEqual(qa.root_count(200, json.dumps({root: 7})), (("exact", 7), None))
        parsed, why = qa.root_count(200, "{}")
        self.assertIsNone(parsed)
        self.assertEqual(why, "missing root %s: the UI would show 0 (HTTP 200, body 2 bytes, 0 entries)" % root)
        self.assertIn("HTTP 502", qa.root_count(502, "bad gateway body")[1])
        self.assertNotIn("bad gateway", qa.root_count(502, "bad gateway body")[1])
        self.assertIn("not JSON", qa.root_count(200, "oops")[1])
        self.assertIn("a list where a map", qa.root_count(200, "[1]")[1])
        self.assertIn("no answer", qa.root_count(None, "connection refused")[1])

    def test_a_template_is_filled_with_the_value_as_it_is(self):
        template = {"a": ["{conceptPath}", {"b": "{conceptPath}"}], "c": "{other}", "d": "x{conceptPath}"}
        path = '\\a "quoted"\\b\\'
        self.assertEqual(qa.fill(template, conceptPath=path), {"a": [path, {"b": path}], "c": "{other}", "d": "x{conceptPath}"})
        self.assertEqual(template["a"][0], "{conceptPath}")  # the template is not changed


class FrontendFixturesTest(unittest.TestCase):
    """fixtures/frontend: what the website sends, with the commit it was read at."""

    def load(self, name):
        with open(os.path.join(qa.FRONTEND_FIXTURES, name), encoding="utf-8") as f:
            return json.load(f)

    def test_the_bodies_are_what_buildrequest_serialises(self):
        landing = self.load("open-landing.json")
        self.assertEqual(list(landing["query"]), ["select", "authorizationFilters", "phenotypicClause", "genomicFilters", "expectedResultType", "picsureId", "id"])
        self.assertEqual((landing["query"]["expectedResultType"], landing["query"]["phenotypicClause"], landing["query"]["select"]), ("CROSS_COUNT", None, []))
        explorer, authorized = self.load("open-explorer.json"), self.load("authorized-count.json")
        clause = explorer["query"]["phenotypicClause"]
        self.assertEqual(list(clause), ["operator", "phenotypicClauses", "not"])  # a single filter is wrapped in the root AND group
        self.assertEqual(clause["phenotypicClauses"], [{"phenotypicFilterType": "REQUIRED", "conceptPath": "{conceptPath}", "not": False}])
        self.assertEqual(explorer["query"]["expectedResultType"], "CROSS_COUNT")
        self.assertEqual(authorized["query"]["expectedResultType"], "COUNT")
        self.assertEqual(dict(authorized["query"], expectedResultType="CROSS_COUNT"), explorer["query"])
        for body in (landing, explorer, authorized):
            self.assertNotIn("type", json.dumps(body).replace("phenotypicFilterType", "").replace("expectedResultType", ""))  # the wire form has no type tags

    def test_the_routes_and_headers_are_those_after_the_gateway(self):
        for name, route, access in (("open-landing", "/hpds/open/query/sync", "open"), ("open-explorer", "/hpds/open/query/sync", "open"),
                                    ("authorized-count", "/hpds/auth/query/sync", "authorized")):
            spec, body = qa.frontend_request(name)
            self.assertEqual(spec["route"], route, name)
            self.assertEqual(spec["frontend_path"], "picsure" + route, name)
            self.assertEqual(spec["headers"]["X-Picsure-Access-Type"], access, name)
            self.assertEqual(spec["headers"]["X-Client-Type"], "FRONTEND", name)
            self.assertIn("query", body)
        self.assertEqual(qa.frontend_request("open-landing")[0]["headers"]["X-User-Id"], "OPEN_ACCESS:{host}")
        spec, body = qa.frontend_request("dictionary")
        self.assertEqual(spec["route"], ["/concepts?page_number=1&page_size=1", "/facets"])
        self.assertEqual(body, {"facets": [], "search": "", "consents": []})

    def test_the_provenance_names_the_commit_and_the_sources(self):
        prov = self.load("provenance.json")
        self.assertRegex(prov["commit"], r"^[0-9a-f]{40}$")
        self.assertEqual(prov["branch"], "main")
        self.assertTrue(prov["sources"])
        self.assertTrue(all(p.startswith("src/") and p.endswith(".ts") for p in prov["sources"]))
        for must in ("src/lib/query/build.ts", "src/lib/query/counts/providers.ts", "src/lib/api/client.ts"):
            self.assertIn(must, prov["sources"])

    def test_the_fixtures_hold_no_study_accession_but_the_placeholders(self):
        for name in os.listdir(qa.FRONTEND_FIXTURES):
            with open(os.path.join(qa.FRONTEND_FIXTURES, name), encoding="utf-8") as f:
                self.assertEqual(set(re.findall(r"phs\d{6}", f.read())) - {"phs000000", "phs999999", "phs123456"}, set(), name)


if __name__ == "__main__":
    unittest.main()
