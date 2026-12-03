"""The synthetic global partition (gen-global.py), its truth, how lane 2 loads it, and the judge of `make qa-global`."""
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
STACK = os.path.dirname(HERE)
sys.path.insert(0, STACK)

import compare
import datagen
import global_expect
import lane
import pheno

ROOT = "\\_studies_consents\\"


def combined(patients=80):
    return datagen.generate(patients, 8, 20261018)


def consents_of(rows):
    return pheno.route_combined(rows).consents


def run_cli(script, *args):
    return subprocess.run([sys.executable, os.path.join(STACK, script)] + list(args), check=True, capture_output=True, text=True)


def paths_of(rows):
    out = {}
    for r in rows:
        out.setdefault(r[1], set()).add(r[0])
    return out


class GenerateGlobalTest(unittest.TestCase):
    def setUp(self):
        self.consents = consents_of(combined())
        self.rows = datagen.generate_global(self.consents)

    def test_the_root_has_one_row_per_patient_with_a_consent(self):
        roots = [r for r in self.rows if r[1] == ROOT]
        self.assertEqual(len(roots), len(self.consents))
        self.assertEqual({r[0] for r in roots}, {str(p) for p in self.consents})
        self.assertGreater(len(self.consents), 50)
        self.assertNotIn("1002", {r[0] for r in roots})  # patient 3 of the dataset has no consent at all

    def test_one_consents_row_per_patient_consent(self):
        rows = [r for r in self.rows if r[1] == datagen.CONSENTS_PATH]
        self.assertEqual(sorted((int(r[0]), r[3]) for r in rows), sorted((p, c) for p, cs in self.consents.items() for c in cs))
        self.assertTrue(any(len(cs) > 1 for cs in self.consents.values()))

    def test_the_three_levels_under_the_root(self):
        paths = paths_of(self.rows)
        for study in ("phs000000", "phs999999", "phs123456", "tutorial-biolincc_test"):
            self.assertIn(ROOT + study + "\\", paths)
        self.assertIn(ROOT + "phs000000\\c1\\", paths)
        self.assertIn(ROOT + "phs000000\\c2\\", paths)
        self.assertNotIn(ROOT + "tutorial-biolincc_test\\tutorial-biolincc_test\\", paths)  # a bare consent has no group below its study
        everyone = {str(p) for p in self.consents}
        self.assertEqual(paths[ROOT], everyone)
        for path, patients in paths.items():
            if path.startswith(ROOT) and path != ROOT:
                self.assertLessEqual(patients, everyone, path)
        study = {str(p) for p, cs in self.consents.items() if any(c.startswith("phs000000.") for c in cs)}
        self.assertEqual(paths[ROOT + "phs000000\\"], study)
        c1 = {str(p) for p, cs in self.consents.items() if "phs000000.c1" in cs}
        self.assertEqual(paths[ROOT + "phs000000\\c1\\"], c1)

    def test_source_ids_are_made_up_and_every_patient_has_them(self):
        everyone = {str(p) for p in self.consents}
        paths = paths_of(self.rows)
        self.assertEqual(paths[datagen.SOURCE_SUBJECT_PATH], everyone)
        self.assertEqual(paths[datagen.SOURCE_SAMPLE_PATH], everyone)
        values = {r[3] for r in self.rows if r[1] in (datagen.SOURCE_SUBJECT_PATH, datagen.SOURCE_SAMPLE_PATH)}
        self.assertTrue(all(re.match(r"^SRC-(SUBJ|SAMP)-\d+(-\d+)?$", v) for v in values), values)

    def test_the_no_root_variant_differs_only_by_the_root_rows(self):
        without = datagen.generate_global(self.consents, root=False)
        self.assertNotIn(ROOT, paths_of(without))
        self.assertEqual([r for r in self.rows if r[1] != ROOT], without)

    def test_nothing_but_placeholder_accessions_and_every_row_has_five_fields(self):
        self.assertTrue(all(len(r) == 5 for r in self.rows))
        self.assertEqual(set(re.findall(r"phs\d{6}", datagen.render(self.rows))), {"phs000000", "phs999999", "phs123456"})

    def test_the_global_file_is_not_split_by_the_splitters_rules(self):
        # no row of it is rejected, and a study node under the root (depth 1 is `_studies_consents`) is not a study partition of the splitter
        routed = pheno.route_combined(self.rows)
        self.assertEqual(routed.rejected, [])


class CliTest(unittest.TestCase):
    def write_input(self, d):
        path = os.path.join(d, "in.csv")
        run_cli("gen-combined.py", path)
        return path

    def test_deterministic_and_the_flag_leaves_the_root_out(self):
        with tempfile.TemporaryDirectory() as d:
            inp = self.write_input(d)
            a, b, c = (os.path.join(d, n) for n in ("a.csv", "b.csv", "c.csv"))
            run_cli("gen-global.py", inp, a)
            run_cli("gen-global.py", inp, b)
            run_cli("gen-global.py", "--no-root", inp, c)
            with open(a, "rb") as fa, open(b, "rb") as fb:
                self.assertEqual(fa.read(), fb.read())
            with_root = paths_of(pheno.read_rows(a))
            no_root = paths_of(pheno.read_rows(c))
            patients = {str(p) for p in consents_of(list(pheno.read_rows(inp)))}
            self.assertEqual(with_root[ROOT], patients)
            self.assertNotIn(ROOT, no_root)
            self.assertEqual({k: v for k, v in with_root.items() if k != ROOT}, no_root)

    def test_usage(self):
        r = subprocess.run([sys.executable, os.path.join(STACK, "gen-global.py")], capture_output=True, text=True)
        self.assertEqual(r.returncode, 2)


class TruthTest(unittest.TestCase):
    def test_the_global_partition_truth_counts_the_root_and_is_not_a_study(self):
        consents = consents_of(combined())
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "_global-allConcepts.csv")
            datagen.write(path, datagen.generate_global(consents))
            truth = pheno.truth_global_partition(path)
        self.assertEqual(truth.name, pheno.GLOBAL_PARTITION)
        self.assertEqual(pheno.GLOBAL_PARTITION, "_global")
        self.assertEqual(len(truth.concepts[ROOT].patients), len(consents))
        self.assertEqual(len(truth.patients), len(consents))
        self.assertEqual(len(truth.concepts[datagen.CONSENTS_PATH].patients), len(consents))

    def test_the_study_partitions_truth_does_not_have_it(self):
        truth = pheno.build_truth(pheno.route_combined(combined()).partitions)
        self.assertNotIn(pheno.GLOBAL_PARTITION, truth)


class LaneTest(unittest.TestCase):
    def test_global_mode(self):
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("GLOBAL", None)
            self.assertEqual(lane.global_mode(), "on")
        for mode in ("on", "no-root", "off", " No-Root "):
            with mock.patch.dict(os.environ, {"GLOBAL": mode}):
                self.assertEqual(lane.global_mode(), mode.strip().lower())
        with mock.patch.dict(os.environ, {"GLOBAL": "split"}):
            with self.assertRaises(SystemExit):
                lane.global_mode()

    def test_the_global_file_is_named_after_the_partition_next_to_the_split_output(self):
        self.assertEqual(os.path.relpath(lane.global_file("combined"), lane.WORK), os.path.join("combined", "global", "_global-allConcepts.csv"))
        self.assertEqual(lane.GLOBAL_PARTITION, pheno.GLOBAL_PARTITION)

    def test_prepare_writes_the_global_file_for_a_combined_dataset_by_mode(self):
        with tempfile.TemporaryDirectory() as d:
            work = os.path.join(os.path.realpath(d), "work")
            os.makedirs(work)
            for mode, root in (("on", True), ("no-root", False), ("off", None)):
                with mock.patch.object(lane, "WORK", work), mock.patch.dict(os.environ, {"GLOBAL": mode}), mock.patch.object(lane, "work_dir_problem", return_value=None):
                    self.assertEqual(lane.prepare("combined"), 0, mode)
                    path = lane.global_file("combined")
                self.assertEqual(os.path.exists(path), mode != "off", mode)
                if root is not None:
                    self.assertEqual(ROOT in paths_of(pheno.read_rows(path)), root, mode)
                    self.assertEqual(len(paths_of(pheno.read_rows(path))[datagen.CONSENTS_PATH]), len(consents_of(list(pheno.read_rows(os.path.join(work, "combined", "input", "allConcepts_data_analyzer.csv"))))))

    def test_lane_two_loads_the_global_file_as_a_partition_and_the_others_do_not(self):
        with tempfile.TemporaryDirectory() as d:
            work = os.path.join(os.path.realpath(d), "work")
            os.makedirs(os.path.join(work, "combined", "split"))
            os.makedirs(os.path.join(work, "combined", "global"))
            for p in ("phs000000.c1", "phs999999.c1"):
                open(os.path.join(work, "combined", "split", p + "-allConcepts.csv"), "w").close()
            open(os.path.join(work, "combined", "global", "_global-allConcepts.csv"), "w").close()
            with mock.patch.object(lane, "WORK", work):
                self.assertEqual([p for p, _ in lane.partition_files(lane.dpath("combined", "split"))], ["phs000000.c1", "phs999999.c1"])
                seen = []

                def fake_run(cmd, log, cwd=None, env=None):
                    seen.append(cmd)
                    return 1, 0.0

                with mock.patch.object(lane, "run", fake_run), mock.patch.object(lane, "jar", return_value="/x.jar"), mock.patch.object(lane, "rmtree"):
                    key = os.path.join(work, "combined", "encryption_key")
                    open(key, "w").close()
                    lane_dir = os.path.join(work, "combined", "csvloader-split")
                    os.makedirs(lane_dir)
                    done = {}
                    lane.load_csvloader("combined", lane_dir, {}, lambda status, rc, secs, loaded, failed, extra=None, msg=None: done.update(failed=failed) or 0)
        self.assertEqual(sorted(done["failed"]), ["_global", "phs000000.c1", "phs999999.c1"])  # each was tried: the global partition among them


class ExpectedPartitionsTest(unittest.TestCase):
    def test_only_the_csvloader_lane_expects_the_global_partition(self):
        truth = pheno.build_truth({"phs000000.c1": []})
        global_truth = pheno.build_partition(pheno.GLOBAL_PARTITION, [])
        self.assertEqual(list(compare.expected_partitions(truth, global_truth, compare.CSV)), ["phs000000.c1", "_global"])
        for flow in ("picsureloader-split", "picsureloader-combined"):
            self.assertEqual(list(compare.expected_partitions(truth, global_truth, flow)), ["phs000000.c1"])
        self.assertEqual(list(compare.expected_partitions(truth, None, compare.CSV)), ["phs000000.c1"])
        self.assertEqual(list(truth), ["phs000000.c1"])  # the study truth is not changed


def report(rows, exit_code):
    return {"summary": {"exit": exit_code}, "results": [dict(check=c, case=k, status=s, detail=d) for c, k, s, d in rows]}


API_GOOD = [("api.open", "landing", "PASS", ""), ("api.open", "explorer \\a\\", "PASS", ""), ("api.open", "explorer \\b\\", "PASS", ""),
            ("api.open", "dictionary", "SKIP", "no dictionary (--dict)")]
MISSING = "missing root " + ROOT + ": the UI would show 0 (HTTP 200, body 2 bytes, 0 entries)"
API_NO_ROOT = [("api.open", "landing", "FAIL", MISSING), ("api.open", "explorer \\a\\", "FAIL", MISSING), ("api.open", "dictionary", "SKIP", "no dictionary (--dict)")]
GOOD = [("global.layout", "layout", "PASS", ""), ("global.studies_consents", "global has " + ROOT, "PASS", ""),
        ("global.studies_consents", "global root count, authorized HPDS", "PASS", "")] + API_GOOD
NO_ROOT = [("global.layout", "layout", "PASS", ""),
           ("global.studies_consents", "_global has " + ROOT, "FAIL", "missing root " + ROOT + ": the open UI total would be 0"),
           ("global.studies_consents", "_global root count", "SKIP", "no root")] + API_NO_ROOT


class ExpectTest(unittest.TestCase):
    def test_with_the_root_everything_passes(self):
        self.assertEqual(global_expect.expect("root", report(GOOD, 0)), (True, ""))

    def test_with_the_root_a_failing_case_or_check_is_not_as_expected(self):
        ok, why = global_expect.expect("root", report(GOOD + [("global.studies_consents", "x", "FAIL", "")], 1))
        self.assertFalse(ok)
        ok, why = global_expect.expect("root", report(GOOD + [("union", "a + b", "FAIL", "")], 1))
        self.assertFalse(ok)
        self.assertIn("union", why)
        self.assertFalse(global_expect.expect("root", report(GOOD, 2))[0])  # inconclusive somewhere
        self.assertFalse(global_expect.expect("root", report(GOOD + [("global.studies_consents", "x", "SKIP", "")], 0))[0])

    def test_without_the_root_only_the_root_case_fails(self):
        self.assertEqual(global_expect.expect("no-root", report(NO_ROOT, 1)), (True, ""))

    def test_without_the_root_another_failure_or_no_failure_is_not_as_expected(self):
        ok, why = global_expect.expect("no-root", report(NO_ROOT + [("partition.patients", "phs000000.c1", "FAIL", "")], 1))
        self.assertFalse(ok)
        self.assertIn("partition.patients", why)
        ok, why = global_expect.expect("no-root", report(NO_ROOT + [("global.studies_consents", "_global root count", "FAIL", "")], 1))
        self.assertFalse(ok)
        self.assertFalse(global_expect.expect("no-root", report(GOOD, 0))[0])  # nothing failed: the check did not see the missing root
        other = [("global.studies_consents", "_global has \\_consents\\", "FAIL", "missing \\_consents\\ in the columnMeta")]
        self.assertFalse(global_expect.expect("no-root", report(other, 1))[0])

    def test_a_report_without_the_check_is_not_as_expected(self):
        for scenario in ("root", "no-root"):
            ok, why = global_expect.expect(scenario, report([("global.layout", "layout", "FAIL", "no global partition")], 1))
            self.assertFalse(ok)
            self.assertIn("no global partition", why)
        self.assertFalse(global_expect.expect("both", report(GOOD, 0))[0])

    def test_the_open_route_must_have_run_in_both_scenarios(self):
        # no api.open row at all (the API layer was not up), or only skipped ones, is not as expected
        for scenario, rows, code in (("root", GOOD, 0), ("no-root", NO_ROOT, 1)):
            without = [r for r in rows if r[0] != "api.open"]
            ok, why = global_expect.expect(scenario, report(without, code))
            self.assertFalse(ok, scenario)
            self.assertIn("landing", why)
            skipped = without + [("api.open", "landing", "SKIP", "no query-service (--api)"), ("api.open", "explorer", "SKIP", "no query-service (--api)")]
            self.assertFalse(global_expect.expect(scenario, report(skipped, code))[0], scenario)

    def test_with_the_root_every_open_route_case_passes_and_there_is_an_explorer_case(self):
        landing_only = [r for r in GOOD if not r[1].startswith("explorer")]
        ok, why = global_expect.expect("root", report(landing_only, 0))
        self.assertFalse(ok)
        self.assertIn("explorer", why)
        for status in ("FAIL", "INCONCLUSIVE", "SKIP"):
            rows = [(c, k, status if k == "explorer \\b\\" else st, d) for c, k, st, d in GOOD]
            self.assertFalse(global_expect.expect("root", report(rows, 1 if status == "FAIL" else 0))[0], status)
        extra = GOOD + [("api.open", "something else", "PASS", "")]
        self.assertFalse(global_expect.expect("root", report(extra, 0))[0])
        with_dictionary = [r for r in GOOD if r[1] != "dictionary"] + [("api.open", "dictionary concepts", "PASS", ""), ("api.open", "dictionary studies", "PASS", "")]
        self.assertEqual(global_expect.expect("root", report(with_dictionary, 0)), (True, ""))
        self.assertFalse(global_expect.expect("root", report([r for r in with_dictionary if r[1] != "dictionary studies"] + [("api.open", "dictionary studies", "FAIL", "")], 1))[0])

    def test_without_the_root_every_open_route_case_fails_and_names_the_missing_root(self):
        passing = [(c, k, "PASS" if k == "landing" else st, "" if k == "landing" else d) for c, k, st, d in NO_ROOT]
        ok, why = global_expect.expect("no-root", report(passing, 1))
        self.assertFalse(ok)
        self.assertIn("landing", why)
        other_reason = [(c, k, st, "HTTP 404, no count (body 13 bytes)" if c == "api.open" and st == "FAIL" else d) for c, k, st, d in NO_ROOT]
        ok, why = global_expect.expect("no-root", report(other_reason, 1))
        self.assertFalse(ok)  # a failure that does not name the missing root is not the one this scenario expects
        self.assertIn("naming the missing root", why)
        landing_only = [r for r in NO_ROOT if not r[1].startswith("explorer")]
        self.assertFalse(global_expect.expect("no-root", report(landing_only, 1))[0])

    def test_without_the_root_the_open_route_failures_are_not_a_pass_for_another_check(self):
        rows = NO_ROOT + [("partition.patients", "phs000000.c1", "FAIL", "")]
        ok, why = global_expect.expect("no-root", report(rows, 1))
        self.assertFalse(ok)
        self.assertIn("partition.patients", why)
        self.assertEqual(global_expect.expect("no-root", report(NO_ROOT, 1)), (True, ""))

    def test_cli(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "qa.json")
            with open(path, "w") as f:
                json.dump(report(GOOD, 0), f)
            self.assertEqual(subprocess.run([sys.executable, os.path.join(STACK, "global_expect.py"), "root", path], capture_output=True).returncode, 0)
            self.assertEqual(subprocess.run([sys.executable, os.path.join(STACK, "global_expect.py"), "no-root", path], capture_output=True).returncode, 1)
            self.assertEqual(subprocess.run([sys.executable, os.path.join(STACK, "global_expect.py"), "root", os.path.join(d, "none.json")], capture_output=True).returncode, 1)


if __name__ == "__main__":
    unittest.main()
