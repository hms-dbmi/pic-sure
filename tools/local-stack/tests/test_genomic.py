"""The genomic fixture (genomic.py), the wiring of the genomic settings, and the genomic checks of qa.py against fake services.
No docker, no loader run: the loader is replaced by a function that lays down what it would write."""
import contextlib
import csv
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.parse
from typing import ClassVar
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
STACK = os.path.dirname(HERE)
sys.path.insert(0, STACK)
sys.path.insert(0, HERE)

from test_guard import copy_stack
from test_qa import DATA, Fake, serve, variant, write_store

import genomic
import qa

PROFILE = os.path.join(genomic.ROOT, "services", "pic-sure-hpds", "service", "src", "main", "resources", "application-bdc-auth-dev.properties")


def tiny_vcf(path, samples, rows):
    with open(path, "w", encoding="utf-8") as f:
        f.write("##fileformat=VCFv4.2\n")
        f.write("#CHROM\tPOS\tID\tREF\tALT\tQUAL\tFILTER\tINFO\tFORMAT\t" + "\t".join(samples) + "\n")
        f.writelines("\t".join([chrom, pos, ".", ref, alt, ".", ".", info, "GT"] + gts) + "\n" for chrom, pos, ref, alt, info, gts in rows)


class VcfTest(unittest.TestCase):
    def test_zygosity_follows_the_loaders_character_sum(self):
        self.assertEqual([genomic.zygosity(g) for g in ("0/1", "1/0", "0|1", "1|0")], ["0/1"] * 4)
        self.assertEqual([genomic.zygosity(g) for g in ("1/1", "1|1")], ["1/1"] * 2)
        self.assertEqual([genomic.zygosity(g) for g in ("0/0", "0|0", "./.", "")], [None] * 4)

    def test_the_spec_is_the_loaders_six_part_spec(self):
        rec = {"chrom": "chr1", "pos": "10", "ref": "A", "alt": "G", "info": genomic.info_columns("Gene_with_variant=G1;Variant_consequence_calculated=missense;AC=2")}
        self.assertEqual(genomic.spec_of(rec), "chr1,10,A,G,G1,missense")
        rec["info"] = {}
        self.assertEqual(genomic.spec_of(rec), "chr1,10,A,G,NULL,NULL")

    def test_read_vcf(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "a.vcf")
            tiny_vcf(path, ["S1", "S2"], [("chr1", "10", "A", "G", "Gene_with_variant=G1", ["0/1", "0/0"])])
            samples, records = genomic.read_vcf(path)
        self.assertEqual(samples, ["S1", "S2"])
        self.assertEqual(records[0]["genotypes"], ["0/1", "0/0"])


class AssignTest(unittest.TestCase):
    MEMBERS: ClassVar[dict] = {"phs000000.c1": [1, 2, 3], "phs000000.c2": [3, 4], "phs999999.c1": [5, 6], "tutorial": [7]}

    def test_every_patient_once_across_partitions_and_orphans_last(self):
        plan = genomic.assign([f"S{i}" for i in range(20)], self.MEMBERS, 2, 2)
        ids = [pid for _, pid, _ in plan]
        self.assertEqual(len(ids), len(set(ids)))
        self.assertEqual(set(ids) - set(range(1, 8)), {1007, 1008})  # two orphans, above every real id
        self.assertEqual(sorted(set(range(1, 8)) - set(ids)), [])

    def test_studies_are_whole_groups_and_orphans_are_in_the_last_group(self):
        plan = genomic.assign([f"S{i}" for i in range(20)], self.MEMBERS, 2, 2)
        group = {pid: g for _, pid, g in plan}
        self.assertEqual({group[i] for i in (1, 2, 3, 4)}, {0})  # phs000000.c1 and c2 are one study
        self.assertEqual({group[i] for i in (5, 6)}, {1})
        self.assertEqual({group[1007], group[1008]}, {1})

    def test_the_best_samples_are_spread_over_the_partitions(self):
        plan = genomic.assign([f"S{i}" for i in range(4)], self.MEMBERS, 1, 2)
        first = {pid for _, pid, _ in plan}
        self.assertEqual(len(first), 4)
        self.assertEqual(len({p for p, ids in self.MEMBERS.items() if set(ids) & first}), 4)

    def test_deterministic(self):
        a = genomic.assign([f"S{i}" for i in range(9)], self.MEMBERS, 2, 2)
        self.assertEqual(a, genomic.assign([f"S{i}" for i in range(9)], self.MEMBERS, 2, 2))


class FixtureBase(unittest.TestCase):
    """build_fixture on three tiny VCFs, the loader replaced by one that writes the store marker."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = os.path.join(self.tmp.name, "tools", "local-stack")
        self.work = os.path.join(self.root, "work")
        os.makedirs(self.work)
        self.vcf = os.path.join(self.tmp.name, "vcf")
        os.makedirs(self.vcf)
        samples = [f"S{i}" for i in range(8)]
        gts = [["0/1", "1/1", "0/0", "0/1", "0/0", "0/0", "0/1", "0/0"], ["0/0", "0/1", "0/1", "0/0", "1/1", "0/0", "0/0", "0/1"]]
        for name, chrom in genomic.VCFS:
            tiny_vcf(os.path.join(self.vcf, name), samples, [("chr" + chrom, "10", "A", "G", "Gene_with_variant=G1;Variant_severity=LOW", gts[0]),
                                                           ("chr" + chrom, "20", "C", "T", "Gene_with_variant=G2;Variant_severity=HIGH", gts[1])])
        self.split = os.path.join(self.tmp.name, "split")
        os.makedirs(self.split)
        for part, ids in {"phs000000.c1": [1, 2, 3], "phs999999.c1": [4, 5, 6]}.items():
            with open(os.path.join(self.split, part + "-allConcepts.csv"), "w", newline="") as f:
                csv.writer(f, quoting=csv.QUOTE_ALL).writerows([str(i), "\\" + part + "\\x\\", "1", "", ""] for i in ids)
        self.jar = os.path.join(self.tmp.name, "loader.jar")
        open(self.jar, "w").close()

    def build(self, **kw):
        def fake_loader(jar, index, storage, merged):
            for chrom in ("chr20", "chr21", "chr4"):
                os.makedirs(os.path.join(storage, chrom))
                open(os.path.join(storage, chrom, "variantStore.javabin"), "w").close()

        out = os.path.join(self.work, "genomic", "fixture")
        env = {"WORK_DIR": self.work}
        with mock.patch.dict(os.environ, env), mock.patch.object(genomic, "HERE", self.root), mock.patch.object(genomic, "run_loader", fake_loader), \
                mock.patch.object(genomic, "VCF_DIR", self.vcf):
            genomic.build_fixture(out, self.jar, self.split, vcf_dir=self.vcf, **kw)
        return out


class FixtureTest(FixtureBase):
    def test_layout_manifest_and_index(self):
        out = self.build(orphans=1)
        self.assertEqual(genomic.problems(os.path.join(out, "all")), [])
        with open(os.path.join(out, "genomic.json")) as f:
            m = json.load(f)
        self.assertEqual(sorted(m["groups"]), ["group1", "group2"])
        self.assertEqual(m["patients"], 7)  # six patients of the phenotype data and one orphan
        self.assertEqual(sorted(m["members"]), ["phs000000.c1", "phs999999.c1"])
        v = next(v for v in m["variants"] if v["chromosome"] == "chr20" and v["pos"] == "10")
        self.assertEqual(v["spec"], "chr20,10,A,G,G1,NULL")
        self.assertTrue(set(v["het"]).isdisjoint(v["hom"]))
        with open(os.path.join(out, "vcfIndex-group1.tsv")) as f:
            lines = f.read().splitlines()
        self.assertEqual(len(lines), 1 + len(genomic.VCFS))
        self.assertEqual(lines[1].split("\t")[1], "20")
        with open(os.path.join(out, "loader.jar")) as f:
            self.assertEqual(f.read().strip(), self.jar)

    def test_the_manifest_holds_the_concepts_of_the_fixtures_patients(self):
        out = self.build(orphans=1)
        with open(os.path.join(out, "genomic.json")) as f:
            m = json.load(f)
        self.assertEqual(sorted(m["concepts"]), ["phs000000.c1", "phs999999.c1"])
        path, ids = next(iter(m["concepts"]["phs000000.c1"].items()))
        self.assertEqual(path, "\\phs000000.c1\\x\\")
        self.assertTrue(set(ids) <= set(m["members"]["phs000000.c1"]))

    def test_membership_is_the_patients_of_the_rows_hpds_loads_and_nothing_else(self):
        with open(os.path.join(self.split, "phs000000.c1-allConcepts.csv"), "a", newline="") as f:
            f.write('"77","\\phs000000\\y\\"\n')  # a short row: not loaded
            f.write('"78","\\phs000000\\y\\","","",""\n')  # no value: not loaded
        self.assertEqual(genomic.members_from_split(self.split), {"phs000000.c1": [1, 2, 3], "phs999999.c1": [4, 5, 6]})

    def test_records_with_the_same_spec_are_one_variant(self):
        vcf = {"file": "f", "chromosome": "1", "samples": ["A", "B", "C"], "records": [
            {"chrom": "chr1", "pos": "5", "ref": "A", "alt": "G", "info": {"Gene_with_variant": "G"}, "genotypes": ["0/1", "0/0", "0/0"]},
            {"chrom": "chr1", "pos": "5", "ref": "A", "alt": "G", "info": {"Gene_with_variant": "G"}, "genotypes": ["0/0", "1/1", "0/0"]},
            {"chrom": "chr1", "pos": "5", "ref": "A", "alt": "G", "info": {"Gene_with_variant": "H"}, "genotypes": ["0/0", "0/0", "0/1"]}]}
        out = genomic.expected([vcf], [("A", 1, 0), ("B", 2, 0), ("C", 3, 0)])
        self.assertEqual([(v["spec"], v["het"], v["hom"]) for v in out], [("chr1,5,A,G,G,NULL", [1], [2]), ("chr1,5,A,G,H,NULL", [3], [])])

    def test_a_missing_loader_jar_is_refused(self):
        with self.assertRaises(SystemExit) as cm:
            genomic.build_fixture(os.path.join(self.work, "x"), os.path.join(self.tmp.name, "none.jar"))
        self.assertIn("no SplitChromosomeVcfLoader jar", str(cm.exception))

    def test_nothing_outside_work_genomic_is_removed(self):
        keep = {"elsewhere": os.path.join(self.tmp.name, "elsewhere"), "work/src": os.path.join(self.work, "src", "tree"), "work/genomic itself": os.path.join(self.work, "genomic")}
        for path in keep.values():
            os.makedirs(path, exist_ok=True)
        os.makedirs(os.path.join(self.work, "genomic", "x"), exist_ok=True)
        keep["work/genomic/.."] = os.path.join(self.work, "genomic", "..")
        keep["work/genomic/x/.."] = os.path.join(self.work, "genomic", "x", "..")
        with mock.patch.dict(os.environ, {"WORK_DIR": self.work}), mock.patch.object(genomic, "HERE", self.root):
            for name, path in keep.items():
                with self.assertRaises(SystemExit, msg=name) as cm:
                    genomic.clear(path)
                self.assertIn("not inside", str(cm.exception))
                self.assertTrue(os.path.isdir(path), name)

    def test_a_foreign_work_directory_is_refused(self):
        foreign = os.path.join(self.tmp.name, "other", "work")
        os.makedirs(os.path.join(foreign, "genomic", "x"))
        with mock.patch.dict(os.environ, {"WORK_DIR": foreign}), mock.patch.object(genomic, "HERE", self.root), self.assertRaises(SystemExit) as cm:
            genomic.clear(os.path.join(foreign, "genomic", "x"))
        self.assertIn("WORK_DIR", str(cm.exception))
        self.assertTrue(os.path.isdir(os.path.join(foreign, "genomic", "x")))

    def test_clear_all_empties_work_genomic_and_falls_back_to_a_container_of_the_local_image(self):
        for d in ("a", "b"):
            os.makedirs(os.path.join(self.work, "genomic", d, "all"))
        with mock.patch.dict(os.environ, {"WORK_DIR": self.work, "HPDS_IMAGE": "local-image:x"}), mock.patch.object(genomic, "HERE", self.root):
            genomic.clear_all()
            self.assertEqual(os.listdir(os.path.join(self.work, "genomic")), [])
            os.makedirs(os.path.join(self.work, "genomic", "c"))
            with mock.patch.object(genomic.shutil, "rmtree", side_effect=PermissionError), mock.patch.object(genomic.subprocess, "run") as run:
                genomic.clear(os.path.join(self.work, "genomic", "c"))
        cmd = run.call_args[0][0]
        self.assertEqual(cmd[:2], ["docker", "run"])
        self.assertIn("local-image:x", cmd)
        self.assertEqual(cmd[cmd.index("--pull") + 1], "never")  # no registry is needed
        self.assertTrue(cmd[-1].endswith("/c"))
        self.assertNotIn("busybox", " ".join(cmd))

    def test_the_fixture_must_be_able_to_tell_scoping_apart(self):
        self.assertIsNone(genomic.check_discriminates({"members": None, "variants": []}))
        m = {"members": {"a": [1], "b": [2]}, "variants": [{"spec": "v1", "het": [1], "hom": []}, {"spec": "v0", "het": [9], "hom": []}]}  # 9 is an orphan
        self.assertIsNotNone(genomic.check_discriminates(m))
        m["variants"].append({"spec": "v2", "het": [1, 2], "hom": []})
        self.assertIsNone(genomic.check_discriminates(m))

    def test_the_scoping_variant_has_carriers_inside_and_in_another_partition_never_only_orphans(self):
        members = {"a": [1, 2], "b": [3], "c": [4]}
        variants = [{"spec": "orphans", "het": [9, 10], "hom": []}, {"spec": "inside only", "het": [1, 2], "hom": []},
                    {"spec": "a and b", "het": [1], "hom": [3]}, {"spec": "a, b and c", "het": [1, 2, 3, 4], "hom": []}]
        v, inside, outside = genomic.scoping_variant(variants, members, ["a"])
        self.assertEqual((v["spec"], inside, outside), ("a, b and c", 2, 2))
        self.assertEqual(genomic.scoping_variant(variants, members, ["a", "b"])[1:], (3, 1))
        self.assertIsNone(genomic.scoping_variant(variants[:2], members, ["a"]))

    def test_expect_reads_the_report_and_the_result_line(self):
        def report(exit_code, rows):
            path = os.path.join(self.tmp.name, "qa.json")
            with open(path, "w") as f:
                json.dump({"summary": {"exit": exit_code}, "results": rows}, f)
            return path

        def log(line):
            path = os.path.join(self.tmp.name, "qa.log")
            with open(path, "w") as f:
                f.write("noise\n" + line + "\n")
            return path

        named = {"status": "FAIL", "check": "genomic.startup", "detail": "x; genomic data directory has no dataset folders"}
        self.assertTrue(genomic.expect("fixture", report(0, []), log("QA PASS [phenotype + genomic]: 1 pass"))[0])
        self.assertTrue(genomic.expect("off", report(0, []), log("QA PASS [phenotype only]: 1 pass"))[0])
        self.assertFalse(genomic.expect("off", report(0, []), log("QA PASS [phenotype + genomic]: 1 pass"))[0])  # the wrong scenario ran
        self.assertFalse(genomic.expect("fixture", report(2, []), log("QA INCONCLUSIVE [phenotype + genomic]: 1 pass"))[0])
        self.assertTrue(genomic.expect("empty", report(1, [named]), log("QA FAIL [phenotype + genomic]: 0 pass, 2 fail"))[0])
        # not as expected: inconclusive, a crash (no report), a FAIL for another reason, a FAIL that does not name the cause
        self.assertFalse(genomic.expect("empty", report(2, [dict(named, status="INCONCLUSIVE")]), log("QA INCONCLUSIVE [phenotype + genomic]: 0 pass"))[0])
        self.assertFalse(genomic.expect("empty", os.path.join(self.tmp.name, "none.json"), log("QA FAIL [phenotype + genomic]"))[0])
        self.assertFalse(genomic.expect("empty", report(1, [dict(named, check="genomic.consent")]), log("QA FAIL [phenotype + genomic]"))[0])
        self.assertFalse(genomic.expect("empty", report(1, [dict(named, detail="the HPDS is unreachable")]), log("QA FAIL [phenotype + genomic]"))[0])
        self.assertFalse(genomic.expect("empty", report(1, [named]), log("QA FAIL [phenotype only]"))[0])


class PreflightTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.all = os.path.join(self.tmp.name, "all")
        os.makedirs(self.all)

    def store(self, group, chrom):
        d = os.path.join(self.all, group, chrom)
        os.makedirs(d)
        open(os.path.join(d, "variantStore.javabin"), "w").close()

    def test_an_empty_directory_is_named(self):
        found = genomic.problems(self.all)
        self.assertEqual(len(found), 1)
        self.assertIn("genomic data directory has no dataset folders", found[0])
        open(os.path.join(self.all, "stray-file"), "w").close()  # a file is not a dataset folder
        self.assertIn("no dataset folders", genomic.problems(self.all)[0])

    def test_a_missing_directory(self):
        self.assertIn("does not exist", genomic.problems(os.path.join(self.tmp.name, "none"))[0])
        self.assertTrue(genomic.problems(""))

    def test_a_group_without_chromosomes_and_a_chromosome_without_a_store(self):
        os.makedirs(os.path.join(self.all, "g1"))
        self.assertTrue(any("study group folder g1 has no chromosome folders" in p for p in genomic.problems(self.all)))
        os.makedirs(os.path.join(self.all, "g2", "chr1"))
        self.assertTrue(any("g2/chr1 has no variantStore.javabin" in p for p in genomic.problems(self.all)))

    def test_a_valid_layout_has_no_problem_and_the_limits_are_those_of_hpds(self):
        self.store("g1", "chr1")
        self.assertEqual(genomic.problems(self.all), [])
        self.assertEqual(genomic.summary(self.all), (1, 1))
        for i in range(genomic.MAX_GROUPS):
            self.store(f"h{i}", "chr1")
        self.assertTrue(any("at most 10" in p for p in genomic.problems(self.all)))

    def test_the_cli_exits_1_with_the_reason(self):
        r = subprocess.run([sys.executable, os.path.join(STACK, "genomic.py"), "check", self.all], capture_output=True, text=True, check=False)
        self.assertEqual(r.returncode, 1)
        self.assertIn("FAIL genomic pre-flight: genomic data directory has no dataset folders", r.stderr)


class WiringBase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.stack = copy_stack(os.path.realpath(self.tmp.name))

    def dry(self, *args, ok=True):
        r = subprocess.run(["make", "-C", self.stack, "--no-print-directory", "-n", *args], capture_output=True, text=True, check=False)
        if ok:
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        return r.stdout + r.stderr


class WiringTest(WiringBase):
    def test_the_settings_are_those_of_the_bdc_authorized_profile(self):
        with open(PROFILE) as f:
            props = dict(ln.split("=", 1) for ln in f.read().splitlines() if "=" in ln and not ln.startswith("#"))
        props = {k.strip(): v.strip() for k, v in props.items()}
        self.assertEqual(props["hpds.genomicProcessor.impl"], genomic.IMPL)
        self.assertEqual(props["HPDS_GENOMIC_DATA_DIRECTORY"], genomic.CONTAINER_DIR)
        with open(os.path.join(STACK, "Makefile")) as f:
            text = f.read()
        self.assertIn(f"-Dhpds.genomicProcessor.impl={genomic.IMPL} -DHPDS_GENOMIC_DATA_DIRECTORY={genomic.CONTAINER_DIR}", text)
        self.assertRegex(text, r"(?m)^GENOMIC_ACCESS := \$\(if \$\(GENOMIC_ON\),rw,ro\)")

    def test_compose_hands_the_options_and_the_genomic_root_to_hpds_dir_only(self):
        with open(os.path.join(STACK, "docker-compose.yml")) as f:
            text = f.read()
        block = text[text.index("\n  hpds-dir:\n"):]
        block = block[1:block.index("\n\n", 1)]
        self.assertIn("${HPDS_GENOMIC_OPTS:-}", block)
        self.assertIn("${GENOMIC_ROOT:-./work/none}:/opt/local/hpds/all:${GENOMIC_ACCESS:-ro}", block)  # read-only unless it holds genomic data
        self.assertNotIn(":/opt/local/hpds/all", text.replace(block, ""))  # no other service mounts genomic data

    def test_genomic_is_a_variable_with_six_values(self):
        out = self.dry("help", "GENOMIC=bogus", ok=False)
        self.assertIn("one of fixture, empty, off, dir, release, release-gap", out)
        for g in ("fixture", "empty", "off", "release", "release-gap"):
            self.dry("help", "GENOMIC=" + g)

    def test_the_fixture_is_built_before_hpds_dir_starts_and_checked(self):
        out = self.dry("_genomic-prepare", "DATASET=dir", "GENOMIC=fixture", "GENOMIC_SPLIT_DIR=/split")
        self.assertIn("genomic.py build fixture", out)
        self.assertIn('--split-dir "/split"', out)
        self.assertIn("services_ref.py get loader vcf", out)
        self.assertIn("genomic.py check", out)
        self.assertLess(out.index("build fixture"), out.index("genomic.py check"))

    def test_an_empty_directory_is_made_and_the_preflight_can_be_skipped(self):
        out = self.dry("_genomic-prepare", "DATASET=dir", "GENOMIC=empty")
        self.assertIn("genomic.py build empty", out)
        self.assertIn("genomic.py check", out)
        out = self.dry("_genomic-prepare", "DATASET=dir", "GENOMIC=empty", "GENOMIC_PREFLIGHT=off")
        self.assertNotIn("genomic.py check", out)
        self.assertIn("pre-flight skipped", out)

    def test_off_and_the_lanes_have_no_genomic_processor(self):
        for args in (["DATASET=dir", "GENOMIC=off"], ["DATASET=mini", "GENOMIC=fixture"]):
            self.assertNotIn("genomic.py", self.dry("_genomic-prepare", *args), args)
            out = self.dry("qa", *args, "HPDS_DIR=/a", "KEY_FILE=/k")
            self.assertNotIn("--genomic-dir", out, args)
        out = subprocess.run(["make", "-C", self.stack, "--no-print-directory", "-pn", "help", "DATASET=dir", "GENOMIC=off"], capture_output=True, text=True, check=False).stdout
        self.assertRegex(out, r"(?m)^HPDS_GENOMIC_OPTS :=\s*$")

    def test_qa_is_told_where_the_genomic_directory_and_the_expected_answers_are(self):
        out = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k", "GENOMIC=fixture", "GENOMIC_SPLIT_DIR=/split")
        self.assertRegex(out, r'--genomic-dir "[^"]*/work/genomic/fixture/all"')
        self.assertRegex(out, r'--genomic-manifest "[^"]*/work/genomic/fixture/genomic.json"')
        self.assertNotIn("--pheno-split", out)  # the split directory builds the fixture only; it does not change the phenotype checks of the run

    def test_clean_and_clean_data_remove_work_genomic_through_genomic_py(self):
        for target in ("clean", "clean-data"):
            out = self.dry(target)
            self.assertIn("genomic.py clear-all", out, target)
            self.assertLess(out.index("guard-work"), out.index("genomic.py clear-all"), target)


# ----------------------------------------------------------------------------------------------------------------------------
# qa.py: genomic checks

VARIANTS = [
    {"spec": "chr1,10,A,G,GENE1,missense", "chromosome": "chr1", "pos": "10", "ref": "A", "alt": "G", "info": {"Gene_with_variant": "GENE1", "Variant_severity": "LOW"},
     "het": [1, 4, 9], "hom": [5]},
    {"spec": "chr1,20,C,T,GENE2,synonymous", "chromosome": "chr1", "pos": "20", "ref": "C", "alt": "T", "info": {"Gene_with_variant": "GENE2", "Variant_severity": "HIGH"},
     "het": [2], "hom": [3, 6]},
    {"spec": "chr2,30,G,A,GENE3,intron", "chromosome": "chr2", "pos": "30", "ref": "G", "alt": "A", "info": {"Gene_with_variant": "GENE3", "Variant_severity": "LOW"},
     "het": [1, 3, 5], "hom": []},
]
MEMBERS = {p: sorted(set().union(*c.values())) for p, c in DATA.items()}
CONCEPTS = {p: {path: sorted(ids) for path, ids in c.items()} for p, c in DATA.items()}
LOG = "16 patient ids loaded from patient partitions"
JAVA_OPTS = f"-Xmx1g -Dhpds.genomicProcessor.impl={genomic.IMPL} -DHPDS_GENOMIC_DATA_DIRECTORY={genomic.CONTAINER_DIR}"


class FakeGenomic(Fake):
    """The fake HPDS with genomic filters: the carriers of the fixture variants, within the patients of the caller's consents."""
    variants: ClassVar[list] = VARIANTS
    scope_leak = False  # answers for every fixture patient whatever the consents
    skew = 0  # added to every genomic count

    @staticmethod
    def consents_of(q):
        """The consents of a query: userConsents, or the values of its authorizationFilters (the query model of an older HPDS has no userConsents)."""
        if q.get("authorizationFilters"):
            return [v for f in q["authorizationFilters"] for v in f["values"]]
        return [c["value"] for c in q.get("userConsents") or []]

    def carriers(self, key, values):
        zyg = set(values or ("0/1", "1/1"))
        pick = [v for v in self.variants if v["spec"] == key or ",".join(v["spec"].split(",")[:4]) == key]
        return set().union(set(), *({p for z, ids in (("0/1", v["het"]), ("1/1", v["hom"])) if z in zyg for p in ids} for v in pick))

    def answer(self, body):
        q = body["query"]
        if q["expectedResultType"] == "INFO_COLUMN_LISTING":
            return self.reply(200, json.dumps([{"key": k} for k in ("Gene_with_variant", "Variant_severity")]))
        filters = q.get("genomicFilters")
        if filters is None:
            return super().answer(body)
        parts = self.partitions(self.consents_of(q))
        if parts is None:
            return self.reply(*self.none_reply, "text/plain")
        granted = set().union(set(), *(MEMBERS[p] for p in parts))
        clause = q.get("phenotypicClause")
        if clause:
            granted &= set().union(set(), *(self.data[p].get(clause["conceptPath"], set()) for p in parts))
        if self.scope_leak:
            granted = {1, 2, 3, 4, 5, 6, 9}
        hit = None
        info = {f["key"]: f["values"] for f in filters if f["key"] in ("Gene_with_variant", "Variant_severity")}
        for f in filters:
            if f["key"] in info:
                continue
            s = self.carriers(f["key"], f.get("values"))
            hit = s if hit is None else hit & s
        if info:
            match = [v for v in self.variants if all(v["info"].get(k) in vals for k, vals in info.items())]
            s = set().union(set(), *({p for p in v["het"] + v["hom"]} for v in match))
            hit = s if hit is None else hit & s
        return self.reply(200, str(len(granted & (hit or set())) + self.skew), "text/plain")


class GenomicQaBase(unittest.TestCase):
    """The set-up of the genomic checks against fake services: a store, a genomic directory, a manifest and a runner of the battery."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        t = self.tmp.name
        self.store = os.path.join(t, "store")
        write_store(self.store)
        self.all = os.path.join(t, "all")
        os.makedirs(os.path.join(self.all, "group1", "chr1"))
        open(os.path.join(self.all, "group1", "chr1", "variantStore.javabin"), "w").close()
        self.parts_manifest = os.path.join(t, "partitions.json")  # the phenotype source of truth of the battery, as in QaTest
        with open(self.parts_manifest, "w") as f:
            json.dump({"partitions": [{"name": p, "patients": len(set().union(*c.values())), "observations": sum(len(x) for x in c.values()) * 2} for p, c in DATA.items()]}, f)
        self.manifest = os.path.join(t, "genomic.json")
        self.write_manifest()

    def write_manifest(self, **over):
        body = {"patients": 16, "members": MEMBERS, "concepts": CONCEPTS, "variants": VARIANTS, "groups": {"group1": 16}, "chromosomes": ["chr1"]}
        body.update(over)
        with open(self.manifest, "w") as f:
            json.dump(body, f)

    def run_qa(self, hpds, logs=lambda c: LOG, env=None, extra=(), genomic_dir=None, state=lambda c: {"running": True, "exit": 0}):
        argv = ["--hpds", hpds, "--store", self.store, "--report-dir", os.path.join(self.tmp.name, "report"), "--sample", "2",
                "--manifest", self.parts_manifest, "--genomic-dir", genomic_dir or self.all, "--genomic-manifest", self.manifest, "--hpds-container", "picsure-local-hpds-dir"]
        env = [f"JAVA_OPTS={JAVA_OPTS}"] if env is None else env
        rep, _ = qa.run(qa.parse(argv + list(extra)), lambda n: None, lambda c: env, logs, state)
        return rep

    def failing(self, rep):
        return sorted({(r["check"], r["case"]) for r in rep.results if r["status"] == qa.FAIL})

    def statuses(self, rep, check):
        return {r["status"] for r in rep.results if r["check"] == check}

    def rows(self, rep, check):
        return [r for r in rep.results if r["check"] == check]



class GenomicQaTest(GenomicQaBase):
    def test_a_consistent_genomic_hpds_passes_every_genomic_check(self):
        with serve(variant(FakeGenomic)) as hpds:
            rep = self.run_qa(hpds)
        self.assertEqual(self.failing(rep), [])
        self.assertEqual(rep.exit_code(), 0)
        for check in ("genomic.preflight", "genomic.config", "genomic.patients", "genomic.variant_spec", "genomic.info", "genomic.combined", "genomic.consent"):
            self.assertEqual(self.statuses(rep, check), {qa.PASS}, check)

    def test_scoping_rows_expect_carriers_inside_the_partition_and_never_zero(self):
        with serve(variant(FakeGenomic)) as hpds:
            rep = self.run_qa(hpds)
        scoped = [r for r in self.rows(rep, "genomic.consent") if "inside" in r["case"]]
        self.assertTrue(scoped)
        self.assertTrue(all(r["expected"] > 0 for r in scoped))

    def test_a_cross_partition_leak_is_caught_by_a_partition_scoped_row(self):
        class Leaky(FakeGenomic):
            def answer(self, body):  # a consent of one partition also grants the patients of the others
                q = body["query"]
                if q.get("genomicFilters") is not None and len(q.get("userConsents") or []) == 1 and q["userConsents"][0]["value"] in MEMBERS:
                    q["userConsents"] = [{"value": p} for p in MEMBERS]
                return super().answer(body)

        with serve(variant(Leaky)) as hpds:
            rep = self.run_qa(hpds)
        self.assertTrue([r for r in self.rows(rep, "genomic.consent") if r["status"] == qa.FAIL and "inside" in r["case"]])

    def test_a_genomic_query_that_ignores_the_consents_fails_the_scoping_check(self):
        with serve(variant(FakeGenomic, scope_leak=True)) as hpds:
            rep = self.run_qa(hpds)
        failed = {c for c, _ in self.failing(rep)}
        self.assertIn("genomic.consent", failed)
        self.assertIn("genomic.variant_spec", failed)

    def test_a_wrong_variant_count_fails(self):
        with serve(variant(FakeGenomic, skew=1)) as hpds:
            rep = self.run_qa(hpds)
        self.assertTrue({"genomic.variant_spec", "genomic.info", "genomic.combined"} <= {c for c, _ in self.failing(rep)})

    def test_a_different_genomic_patient_count_fails(self):
        with serve(variant(FakeGenomic)) as hpds:
            rep = self.run_qa(hpds, logs=lambda c: "15 patient ids loaded from patient partitions")
        self.assertEqual(self.failing(rep), [("genomic.patients", "patients in the genomic stores")])

    def test_the_patient_line_is_read_from_the_whole_log(self):
        seen = []
        real = qa.subprocess.run

        def run(cmd, **kw):
            seen.append(cmd)
            return real([sys.executable, "-c", "print('x')"], **kw)

        with mock.patch.object(qa.subprocess, "run", run):
            qa.container_logs("picsure-local-hpds-dir")
        self.assertEqual(seen[0], ["docker", "logs", "picsure-local-hpds-dir"])  # no --tail: the start of the log does not scroll out

    def test_the_genomic_start_checks_come_before_the_phenotype_battery(self):
        with serve(variant(FakeGenomic)) as hpds:
            rep = self.run_qa(hpds)
        order = [r["check"] for r in rep.results]
        self.assertLess(order.index("genomic.patients"), order.index("partition.patients"))
        self.assertLess(order.index("genomic.config"), order.index("partition.patients"))

    def test_no_genomic_processor_in_the_log_fails(self):
        with serve(variant(FakeGenomic)) as hpds:
            rep = self.run_qa(hpds, logs=lambda c: "Started HpdsApplication")
        self.assertEqual({c for c, _ in self.failing(rep)}, {"genomic.patients"})

    def test_a_container_without_the_bdc_settings_fails_the_config_check(self):
        with serve(variant(FakeGenomic)) as hpds:
            rep = self.run_qa(hpds, env=["JAVA_OPTS=-Xmx1g"])
            self.assertEqual({c for c, _ in self.failing(rep)}, {"genomic.config"})
            rep = self.run_qa(hpds, env=["SPRING_PROFILES_ACTIVE=bdc-auth-dev"])
        self.assertEqual(self.failing(rep), [])

    def test_without_the_phenotype_patients_the_counts_per_consent_are_skipped_with_the_reason_and_the_rest_still_runs(self):
        self.write_manifest(members=None, concepts=None)
        with serve(variant(FakeGenomic)) as hpds:
            rep = self.run_qa(hpds)
        self.assertEqual(self.failing(rep), [])
        self.assertEqual({r["status"] for r in rep.results if r["status"] in (qa.FAIL, qa.INCONCLUSIVE)}, set())  # an existing runner keeps exit 0
        self.assertTrue({"genomic.variant_spec", "genomic.consent", "genomic.combined"} <= {r["check"] for r in rep.results if r["status"] == qa.SKIP})
        self.assertIn("GENOMIC_SPLIT_DIR", " ".join(r["detail"] for r in rep.results if r["status"] == qa.SKIP))
        for check in ("genomic.preflight", "genomic.config", "genomic.patients", "genomic.info"):
            self.assertIn(qa.PASS, self.statuses(rep, check), check)
        self.assertIn(qa.PASS, self.statuses(rep, "genomic.consent"))  # unknown consent and no consents are still asked

    def test_without_the_phenotype_patients_a_count_above_the_carriers_still_fails(self):
        self.write_manifest(members=None, concepts=None)
        with serve(variant(FakeGenomic, skew=100)) as hpds:
            rep = self.run_qa(hpds)
        self.assertTrue({"genomic.variant_spec", "genomic.info"} <= {c for c, _ in self.failing(rep)})

    def test_a_missing_manifest_is_inconclusive(self):
        os.remove(self.manifest)
        with serve(variant(FakeGenomic)) as hpds:
            rep = self.run_qa(hpds)
        self.assertEqual((rep.exit_code(), self.statuses(rep, "genomic.patients")), (2, {qa.INCONCLUSIVE}))

    def test_an_empty_genomic_directory_with_the_hpds_down_is_a_fail_naming_the_cause(self):
        empty = os.path.join(self.tmp.name, "empty-all")
        os.makedirs(empty)
        npe = f"Caused by: java.lang.NullPointerException: {qa.STARTUP_NPE}\n\tat ...initializePatientIds"
        rep = self.run_qa("http://127.0.0.1:9", logs=lambda c: npe, genomic_dir=empty)
        self.assertEqual(rep.exit_code(), 1)
        details = " ".join(r["detail"] for r in rep.results if r["status"] == qa.FAIL)
        self.assertIn("genomic data directory has no dataset folders", details)
        self.assertEqual({c for c, _ in self.failing(rep)}, {"genomic.preflight", "genomic.startup"})
        self.assertIn("NullPointerException", details)

    def test_the_preflight_alone_makes_a_down_hpds_a_fail_even_when_the_log_cannot_be_read(self):
        empty = os.path.join(self.tmp.name, "empty-all")
        os.makedirs(empty)
        rep = self.run_qa("http://127.0.0.1:9", logs=lambda c: None, genomic_dir=empty)
        self.assertEqual(rep.exit_code(), 1)
        self.assertIn("no dataset folders", " ".join(r["detail"] for r in rep.results if r["status"] == qa.FAIL))

    def test_an_exited_container_with_genomic_settings_is_a_fail_even_without_a_stack_trace(self):
        rep = self.run_qa("http://127.0.0.1:9", logs=lambda c: "nothing useful", state=lambda c: {"running": False, "exit": 1})
        self.assertEqual(rep.exit_code(), 1)
        self.assertEqual({c for c, _ in self.failing(rep)}, {"genomic.startup"})
        self.assertIn("exited with code 1", self.rows(rep, "genomic.startup")[0]["detail"])

    def test_a_down_hpds_whose_container_is_still_running_with_no_cause_in_the_log_stays_inconclusive(self):
        rep = self.run_qa("http://127.0.0.1:9", logs=lambda c: "nothing useful")
        self.assertEqual((rep.exit_code(), [r["check"] for r in rep.results if r["status"] != qa.PASS]), (2, ["setup"]))
        rep = self.run_qa("http://127.0.0.1:9", logs=lambda c: "nothing useful", state=lambda c: None)  # docker cannot say
        self.assertEqual(rep.exit_code(), 2)

    def test_without_a_genomic_directory_nothing_genomic_runs_and_the_label_says_so(self):
        args = qa.parse(["--hpds", "http://127.0.0.1:9", "--store", self.store])
        self.assertEqual(qa.scenario_label(args), "phenotype only (no genomic processor)")
        with serve(variant(Fake)) as hpds:
            rep, _ = qa.run(qa.parse(["--hpds", hpds, "--store", self.store, "--report-dir", os.path.join(self.tmp.name, "r")]))
        self.assertFalse([r for r in rep.results if r["check"].startswith("genomic")])

    def test_the_label_tells_a_missing_directory_from_an_empty_one(self):
        args = qa.parse(["--hpds", "http://x", "--store", self.store, "--genomic-dir", self.all])
        self.assertIn("1 study group(s), 1 chromosome folder(s)", qa.scenario_label(args))
        empty = os.path.join(self.tmp.name, "empty-all")
        os.makedirs(empty)
        args = qa.parse(["--hpds", "http://x", "--store", self.store, "--genomic-dir", empty])
        self.assertIn("genomic data directory has no dataset folders", qa.scenario_label(args))
        args = qa.parse(["--hpds", "http://x", "--store", self.store, "--genomic-dir", os.path.join(self.tmp.name, "nope")])
        self.assertIn("genomic data directory does not exist", qa.scenario_label(args))
        self.assertNotIn("no dataset folders", qa.scenario_label(args))

    def test_the_final_line_reports_the_scenario(self):
        out = subprocess.run([sys.executable, os.path.join(STACK, "qa.py"), "--hpds", "http://127.0.0.1:9", "--store", self.store, "--genomic-dir", self.all,
                              "--genomic-manifest", self.manifest, "--report-dir", os.path.join(self.tmp.name, "rr")], capture_output=True, text=True, check=False)
        self.assertRegex(out.stdout, r"(?m)^scenario: phenotype \+ genomic \(")
        self.assertRegex(out.stdout, re.compile(r"^QA \w+ \[phenotype \+ genomic\]:", re.MULTILINE))

    def test_a_genomic_directory_with_no_expectations_and_no_fixture_manifest_is_labelled_measured(self):
        out = subprocess.run([sys.executable, os.path.join(STACK, "qa.py"), "--hpds", "http://127.0.0.1:9", "--store", self.store, "--genomic-only", "--genomic-dir", self.all,
                              "--report-dir", os.path.join(self.tmp.name, "rr")], capture_output=True, text=True, check=False)
        self.assertRegex(out.stdout, r"(?m)^scenario: genomic only, measured, not compared \(")
        self.assertRegex(out.stdout, re.compile(r"^QA \w+ \[genomic only, measured, not compared\]:", re.MULTILINE))

    def test_there_is_no_pheno_split_option(self):
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            qa.parse(["--hpds", "http://x", "--store", self.store, "--pheno-split", self.tmp.name])


# ----------------------------------------------------------------------------------------------------------------------------
# a real release: genomic-expected.json, the gates and the counts by grain


class TwiceTest(unittest.TestCase):
    MEMBERS: ClassVar[dict] = {"phs000000.c1": [1, 2, 3], "phs000000.c2": [3, 4], "phs999999.c1": [5, 6], "tutorial": [7]}

    def plan(self, **kw):
        return genomic.assign([f"S{i}" for i in range(20)], self.MEMBERS, 1, 2, **kw)

    def test_default_keeps_every_patient_in_one_group(self):
        ids = [pid for _, pid, _ in self.plan()]
        self.assertEqual(len(ids), len(set(ids)))

    def test_a_chosen_patient_is_in_two_groups_with_the_same_sample(self):
        plan = self.plan(twice=1)
        again = [pid for pid in {p for _, p, _ in plan} if sum(1 for _, q, _ in plan if q == pid) == 2]
        self.assertEqual(len(again), 1)
        rows = [e for e in plan if e[1] == again[0]]
        self.assertEqual(len({s for s, _, _ in rows}), 1)
        self.assertEqual({g for _, _, g in rows}, {0, 1})

    def test_patients_that_consent_in_two_groups_come_first(self):
        members = {"phs000000.c1": [1, 2], "phs999999.c1": [2, 3]}  # patient 2 consents in both studies
        plan = genomic.assign([f"S{i}" for i in range(9)], members, 0, 2, twice=1)
        self.assertEqual(sorted(g for _, pid, g in plan if pid == 2), [0, 1])
        self.assertEqual(len([e for e in plan if e[1] != 2]), 2)

    def test_one_group_cannot_hold_a_patient_twice(self):
        self.assertEqual(len(genomic.assign(["a", "b"], {"phs000000.c1": [1, 2]}, 0, 1, twice=1)), 2)


class ReleaseFixtureTest(FixtureBase):
    """The release-shaped fixture: batch folders holding consent groups, a patient in two batches, an orphan, and genomic-expected.json."""

    def expected(self, **kw):
        out = self.build(**dict({"orphans": 1, "prefix": "batch", "twice": 1}, **kw))
        with open(os.path.join(out, "genomic-expected.json")) as f:
            return out, json.load(f)

    def test_the_expected_file_is_version_1_counts_only(self):
        _out, e = self.expected()
        self.assertEqual(e["version"], 1)
        self.assertEqual(sorted(e["batches"]), ["batch1", "batch2"])
        self.assertEqual(e["chromosomes"], ["4", "20", "21"])
        self.assertEqual(e["info_columns"], [])  # the tiny VCFs have no ##INFO lines
        self.assertEqual(e["groups"]["phs000000.c1"], {"batch": "batch1", "index_samples": 3, "index_patients": 3, "left_out_samples": 0})
        self.assertEqual(e["batches"]["batch1"], {"groups": ["phs000000.c1"], "patients": 3, "objects": None, "bytes": None})
        self.assertEqual(e["batches"]["batch2"]["patients"], 5)  # three patients, the orphan and the patient that is also in batch1
        self.assertEqual((e["patients_sum"], e["cross_partition_patients_index"]), (8, 1))  # 7 patients, one of them loaded twice
        self.assertTrue(all(isinstance(v, str) for v in e["definitions"].values()))
        self.assertFalse(any(k in json.dumps(e) for k in ("1006", "het", "hom")))  # no patient ids

    def test_a_patient_in_three_batches_adds_two(self):
        plan = [("s", 1, 0), ("s", 1, 1), ("s", 1, 2)]
        got = genomic.expected_release("r", [{"chromosome": "1", "info_ids": []}], plan, plan, ["a", "b", "c"], {}, {})
        self.assertEqual((got["patients_sum"], got["cross_partition_patients_index"]), (3, 2))

    def test_the_orphan_and_the_two_batch_patient_are_in_the_manifest(self):
        out, _ = self.expected()
        with open(os.path.join(out, "genomic.json")) as f:
            m = json.load(f)
        self.assertEqual((m["patients"], m["orphans"]), (7, 1))
        self.assertEqual(m["groups"], {"batch1": 3, "batch2": 5})

    def test_panels_name_the_synthetic_genes(self):
        out, _ = self.expected()
        with open(os.path.join(out, "genomic-panel-presence.tsv")) as f:
            self.assertEqual(f.read().splitlines()[1:], ["G1\tsynthetic gene of the fixture", "G2\tsynthetic gene of the fixture"])
        with open(os.path.join(out, "genomic-panel-chromosomes.tsv")) as f:
            rows = [ln.split("\t")[:2] for ln in f.read().splitlines()[1:]]
        self.assertEqual([r[0] for r in rows], ["4", "20", "21"])

    def test_a_dropped_group_is_still_claimed_but_has_no_genomic_patient(self):
        out, e = self.expected(drop="auto", twice=0)
        self.assertEqual(e["groups"]["phs000000.c1"]["index_patients"], 3)  # the expected file still claims the group
        self.assertEqual(sorted(e["batches"]), ["batch2"])  # its batch has nothing loaded
        self.assertEqual(e["patients_sum"], e["batches"]["batch2"]["patients"])  # the sums are those of the store
        with open(os.path.join(out, "genomic.json")) as f:
            m = json.load(f)
        self.assertEqual(m["members"]["phs000000.c1"], [])
        self.assertFalse(os.path.exists(os.path.join(out, "all", "batch1")))

    def test_a_group_that_cannot_be_removed_is_refused(self):
        with self.assertRaises(SystemExit) as cm:
            self.expected(drop="nope")
        self.assertIn("not a partition", str(cm.exception))

    def test_the_default_fixture_writes_the_expected_file_too(self):
        out = self.build(orphans=1)
        with open(os.path.join(out, "genomic-expected.json")) as f:
            self.assertEqual(sorted(json.load(f)["batches"]), ["group1", "group2"])


class FixtureRobustnessTest(FixtureBase):
    def test_a_plain_fixture_is_not_refused_for_a_group_no_presence_filter_could_see(self):
        silent = {"phs000000.c1": 0, "phs999999.c1": 0}
        with mock.patch.object(genomic, "visible_estimate", return_value=silent):
            self.build(orphans=1)  # as on the base: no new refusal
            with self.assertRaises(SystemExit) as cm:
                self.build(orphans=1, prefix="batch", twice=1)
        self.assertIn("no patient with a variant", str(cm.exception))

    def test_an_orphan_is_never_the_second_copy_of_a_patient(self):
        plan = genomic.assign([f"S{i}" for i in range(9)], {"phs000000.c1": [1]}, 3, 2, twice=3)
        orphans = [pid for _, pid, _ in plan if pid > 1]
        self.assertEqual(len(orphans), len(set(orphans)))  # each orphan once
        self.assertEqual(sorted(pid for _, pid, _ in plan if pid == 1), [1, 1])


class PreflightWarningTest(unittest.TestCase):
    def test_a_folder_the_user_cannot_write_is_a_warning_not_a_failure(self):
        with tempfile.TemporaryDirectory() as d:
            os.makedirs(os.path.join(d, "batch1", "chr1"))
            open(os.path.join(d, "batch1", "chr1", "variantStore.javabin"), "w").close()
            with mock.patch.object(genomic.os, "access", return_value=False):
                self.assertEqual(genomic.problems(d), [])
                self.assertIn("not writable by this user", genomic.warnings(d)[0])
                r = subprocess.run([sys.executable, os.path.join(STACK, "genomic.py"), "check", d], capture_output=True, text=True, check=False)
            self.assertEqual(genomic.warnings(d), [])
        self.assertEqual(r.returncode, 0)


class ExpectScenarioTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def judge(self, scenario, code, rows, line):
        rp, lp = os.path.join(self.tmp.name, "qa.json"), os.path.join(self.tmp.name, "qa.log")
        with open(rp, "w") as f:
            json.dump({"summary": {"exit": code}, "results": rows}, f)
        with open(lp, "w") as f:
            f.write(line + "\n")
        return genomic.expect(scenario, rp, lp)

    GATES = [{"check": c, "case": "x", "status": "PASS"} for c in ("genomic.load", "genomic.columns", "genomic.presence", "genomic.groups")]
    PROOF = [{"check": "genomic.load", "case": genomic.CASE_DUPLICATES, "status": "PASS", "got": 1}, {"check": "genomic.release", "case": genomic.CASE_NOT_IN_PHENO, "status": "PASS", "got": 1}]

    def test_release_needs_the_gates_the_duplicate_and_the_orphan(self):
        self.assertTrue(self.judge("release", 0, self.GATES + self.PROOF, "QA PASS [phenotype + genomic]: 1")[0])
        self.assertFalse(self.judge("release", 0, self.GATES, "QA PASS [phenotype + genomic]: 1")[0])
        self.assertFalse(self.judge("release", 0, self.GATES[:3] + self.PROOF, "QA PASS [phenotype + genomic]: 1")[0])
        self.assertFalse(self.judge("release", 2, self.GATES + self.PROOF, "QA INCONCLUSIVE [phenotype + genomic]: 1")[0])

    def test_release_gap_wants_genomic_groups_to_fail_and_nothing_else(self):
        only = [{"check": "genomic.groups", "case": "g", "status": "FAIL"}]
        self.assertTrue(self.judge("release-gap", 1, only, "QA FAIL [phenotype + genomic]: 1")[0])
        self.assertFalse(self.judge("release-gap", 1, only + [{"check": "genomic.load", "case": "x", "status": "FAIL"}], "QA FAIL [phenotype + genomic]")[0])
        self.assertFalse(self.judge("release-gap", 0, [], "QA PASS [phenotype + genomic]")[0])


class FakeRelease(FakeGenomic):
    """The fake genomic HPDS of a release: CATEGORICAL_CROSS_COUNT of the consents, VARIANT_COUNT_FOR_QUERY, the values of the annotation columns."""
    groups: ClassVar[dict] = {"phs000000.c1": {1, 2, 3}, "phs000000.c2": {3, 4}, "phs999999.c1": {3, 5, 6}}  # the values of \\_consents\\
    delay = 0.0  # seconds every genomic answer takes
    variant_status = 200
    no_map = False  # the CATEGORICAL_CROSS_COUNT answer is an empty object
    listing = None  # the INFO_COLUMN_LISTING answer, when set
    values: ClassVar[dict] = {"Variant_severity": ["HIGH", "LOW"], "Variant_class": ["SNV"], "Variant_frequency_as_text": ["Rare"]}
    asked: ClassVar[list] = []
    searched: ClassVar[list] = []  # the terms of the concept searches
    search_status = 200
    search_answer: ClassVar[dict] = {"results": {"phenotypes": {
        "\\_consents\\": {"categorical": True, "categoryValues": ["phs000000.c1", "phs999999.c1", "phs123456.c1"]},
        "\\other\\_consents\\ copy": {"categorical": True, "categoryValues": ["not-a-consent"]}}, "info": {}}, "searchQuery": "\\_consents\\"}

    def reply(self, status, text, ctype="application/json"):
        try:
            super().reply(status, text, ctype)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_GET(self):
        if self.path.startswith("/PIC-SURE/v3/search/values/"):
            column = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)["genomicConceptPath"][0]
            return self.reply(200, json.dumps({"results": self.values.get(column, []), "page": 1, "total": len(self.values.get(column, []))}))
        super().do_GET()

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.seen is not None:
            self.seen.append((self.path, dict(self.headers), body))
        if self.path == "/PIC-SURE/v3/search":  # the concept search (not a query): the categoryValues of the consents concept
            self.searched.append(body["query"])
            if self.search_status != 200:
                return self.reply(self.search_status, "")
            return self.reply(200, json.dumps(self.search_answer))
        q = body["query"]
        if q.get("genomicFilters") and self.delay:
            time.sleep(self.delay)
        self.asked.append(q["expectedResultType"])
        if q["expectedResultType"] == "VARIANT_COUNT_FOR_QUERY":
            if self.variant_status != 200:
                return self.reply(self.variant_status, "")
            info = {f["key"]: f["values"] for f in q["genomicFilters"]}
            match = [v for v in self.variants if all(v["info"].get(k) in vals for k, vals in info.items())]
            return self.reply(200, json.dumps({"count": len(match), "message": "Query ran successfully"}))
        if q["expectedResultType"] == "INFO_COLUMN_LISTING" and self.listing is not None:
            return self.reply(200, json.dumps(self.listing))
        if q["expectedResultType"] == "CATEGORICAL_CROSS_COUNT" and self.no_map:
            return self.reply(200, "{}")
        if q["expectedResultType"] == "CATEGORICAL_CROSS_COUNT":
            base = int(self.count(dict(q, expectedResultType="COUNT")))
            granted = self.granted_for(q)
            wanted = set(q["phenotypicClause"]["values"])
            out = {name: len(granted & ids) for name, ids in self.groups.items() if name in wanted}
            return self.reply(200, json.dumps({"\\_consents\\": out} if base >= 0 else {}))
        self.answer(body)

    def count(self, q):
        self.reply_text = None
        return str(len(self.granted_for(q)))

    def granted_for(self, q):
        parts = self.partitions(self.consents_of(q)) or []
        granted = set().union(set(), *(MEMBERS[p] for p in parts))
        info = {f["key"]: f["values"] for f in q["genomicFilters"] if f["key"] in ("Gene_with_variant", "Variant_severity")}
        match = [v for v in self.variants if all(v["info"].get(k) in vals for k, vals in info.items())]
        return granted & set().union(set(), *({p for p in v["het"] + v["hom"]} for v in match))


class FakeOpenGenomic(Fake):
    """The open HPDS: no genomic processor, a genomic filter is an error."""
    require_filter = False
    answer_with = (500, "")

    def answer(self, body):
        if body["query"].get("genomicFilters"):
            return self.reply(*self.answer_with, "text/plain")
        return super().answer(body)


GROUP_EXPECT = {
    "phs000000.c1": {"batch": "batch1", "index_samples": 3, "index_patients": 3, "left_out_samples": 0},
    "phs000000.c2": {"batch": "batch1", "index_samples": 2, "index_patients": 2, "left_out_samples": 0},
    "phs999999.c1": {"batch": "batch2", "index_samples": 3, "index_patients": 3, "left_out_samples": 0},
}
RELEASE_LOG = "1 duplicate patients found in patient partitions\n16 patient ids loaded from patient partitions"


class ReleaseQaTest(GenomicQaBase):
    """qa.py --genomic-expect against fake services."""

    def setUp(self):
        super().setUp()
        t = self.tmp.name
        self.all = os.path.join(t, "release")
        for batch, chroms in (("batch1", ("chr1", "chr2")), ("batch2", ("chr1",))):
            for c in chroms:
                os.makedirs(os.path.join(self.all, batch, c))
                open(os.path.join(self.all, batch, c, "variantStore.javabin"), "w").close()
        self.expect = os.path.join(t, "genomic-expected.json")
        self.write_expect()
        self.presence = os.path.join(t, "presence.tsv")
        with open(self.presence, "w") as f:
            f.write("gene\tnote\nGENE1\tx\nGENE2\nGENE3\n")
        self.chromosomes = os.path.join(t, "chromosomes.tsv")
        with open(self.chromosomes, "w") as f:
            f.write("chromosome\tgene\n1\tGENE1\n2\tGENE3\n")
        FakeRelease.asked.clear()
        FakeRelease.searched.clear()

    def write_expect(self, **over):
        body = {"version": 1, "release": "r", "chromosomes": ["1", "2"], "info_columns": ["Gene_with_variant", "Variant_severity"],
                "batches": {"batch1": {"groups": ["phs000000.c1", "phs000000.c2"], "patients": 9, "objects": None, "bytes": None},
                            "batch2": {"groups": ["phs999999.c1"], "patients": 8, "objects": 20, "bytes": 1000}},
                "groups": GROUP_EXPECT, "cross_partition_patients_index": 1, "patients_sum": 17, "definitions": {}}
        body.update(over)
        with open(self.expect, "w") as f:
            json.dump(body, f)

    def run_release(self, hpds, opn=None, logs=lambda c: RELEASE_LOG, extra=(), manifest=True):
        extra = ["--genomic-expect", self.expect, "--genomic-panel-presence", self.presence, "--genomic-panel-chromosomes", self.chromosomes, *extra]
        if opn:
            extra += ["--open", opn]
        if not manifest:
            os.remove(self.manifest)
        rep = self.run_qa(hpds, logs=logs, extra=extra, genomic_dir=self.all)
        return rep

    def csv(self, grain):
        with open(os.path.join(self.tmp.name, "report", f"genomic-{grain}.csv"), newline="") as f:
            return list(csv.DictReader(f))

    def written(self, rep):
        qa.write_reports(rep, {"summary": 1}, os.path.join(self.tmp.name, "report"))

    def gate(self, rep, check):
        return {r["status"] for r in rep.results if r["check"] == check}

    def test_a_consistent_release_passes_every_gate_and_every_row_is_pass_or_skip(self):
        with serve(variant(FakeRelease)) as hpds, serve(FakeOpenGenomic) as opn:
            rep = self.run_release(hpds, opn)
        self.assertEqual(self.failing(rep), [])
        for check in ("genomic.load", "genomic.columns", "genomic.presence", "genomic.groups", "genomic.open"):
            self.assertEqual(self.gate(rep, check), {qa.PASS}, check)
        self.assertFalse([r for r in rep.results if r["check"].startswith("genomic.") and r["status"] == qa.INCONCLUSIVE])

    def test_the_fixture_id_checks_are_skipped_with_a_reason_and_never_inconclusive(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds)
        for check in ("genomic.patients", "genomic.variant_spec", "genomic.info", "genomic.combined", "genomic.consent"):
            rows = self.rows(rep, check)
            self.assertEqual({r["status"] for r in rows}, {qa.SKIP}, check)
            self.assertIn("genomic-expected.json", rows[0]["detail"])

    def test_the_five_csv_files_are_written_next_to_qa_json_with_counts(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds)
        self.written(rep)
        out = os.listdir(os.path.join(self.tmp.name, "report"))
        for grain in ("release", "batch", "group", "chromosome", "annotation"):
            self.assertIn(f"genomic-{grain}.csv", out)
        groups = {r["group"]: r for r in self.csv("group")}
        self.assertEqual((groups["phs000000.c1"]["visible_patients"], groups["phs000000.c2"]["visible_patients"], groups["phs999999.c1"]["visible_patients"]), ("3", "2", "3"))
        chrom = {r["gene"]: r for r in self.csv("chromosome")}
        self.assertEqual((chrom["GENE1"]["patients"], chrom["GENE1"]["variants"], chrom["GENE1"]["batches_with_chromosome"]), ("3", "1", "2"))
        self.assertEqual(chrom["GENE3"]["batches_with_chromosome"], "1")
        ann = {(r["gene"], r["column"], r["value"]): r for r in self.csv("annotation")}
        self.assertEqual(ann[("GENE3", "Variant_severity", "LOW")]["patients"], "3")
        self.assertEqual(ann[("GENE3", "Variant_severity", "HIGH")]["patients"], "0")
        release = {r["metric"]: r["value"] for r in self.csv("release")}
        self.assertEqual((release["patients_sum_expected"], release["genomic_patients_loaded"], release["genomic_duplicates_logged"]), ("17", "16", "1"))
        self.assertEqual(release["patients_with_presence_panel_variant"], "6")
        batch = {r["batch"]: r for r in self.csv("batch")}
        self.assertEqual((batch["batch1"]["chromosome_folders"], batch["batch2"]["chromosome_folders"], batch["batch2"]["status"]), ("2", "1", "PASS"))
        self.assertIn("no folder for 1 chromosome", batch["batch2"]["note"])

    def test_the_fixture_path_with_a_manifest_and_no_expect_writes_no_csv(self):
        with serve(variant(FakeGenomic)) as hpds:
            rep = self.run_qa(hpds)
        self.written(rep)
        self.assertFalse([f for f in os.listdir(os.path.join(self.tmp.name, "report")) if f.endswith(".csv")])

    def test_expected_objects_and_bytes_missing_are_a_skip_with_the_reason(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds)
        rows = [r for r in self.rows(rep, "genomic.batch") if "objects and bytes" in r["case"]]
        self.assertEqual([(r["case"], r["status"]) for r in rows], [("batch1 objects and bytes", qa.SKIP)])
        self.assertIn("without a listing", rows[0]["detail"])

    # genomic.load
    def test_load_loaded_plus_duplicates_must_be_the_patients_sum(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds, logs=lambda c: "1 duplicate patients found in patient partitions\n17 patient ids loaded from patient partitions")
        self.assertEqual(self.failing(rep), [("genomic.load", genomic.CASE_LOADED)])

    def test_load_more_duplicates_than_the_index_has_fail(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds, logs=lambda c: "2 duplicate patients found in patient partitions\n15 patient ids loaded from patient partitions")
        self.assertEqual(self.failing(rep), [("genomic.load", genomic.CASE_DUPLICATES)])

    def test_load_no_duplicate_line_means_none_and_a_line_of_zero_is_wrong(self):
        self.write_expect(patients_sum=15, cross_partition_patients_index=0)
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds, logs=lambda c: "15 patient ids loaded from patient partitions")
            self.assertEqual(self.failing(rep), [])
            rep = self.run_release(hpds, logs=lambda c: "0 duplicate patients found in patient partitions\n15 patient ids loaded from patient partitions")
        self.assertEqual(self.failing(rep), [("genomic.load", "duplicate line")])

    def test_load_reads_the_last_loaded_line_and_the_duplicate_line_before_it(self):
        text = "3 duplicate patients found in patient partitions\n10 patient ids loaded from patient partitions\nrestart\n1 duplicate patients found in patient partitions\n15 patient ids loaded from patient partitions"
        self.assertEqual(genomic_log(text), (15, 1))
        self.assertEqual(genomic_log("15 patient ids loaded from patient partitions"), (15, None))
        self.assertEqual(genomic_log("nothing"), (None, None))

    def test_load_a_duplicate_line_of_an_earlier_load_is_not_reused_after_a_restart(self):
        text = "3 duplicate patients found in patient partitions\n10 patient ids loaded from patient partitions\nrestart\n15 patient ids loaded from patient partitions"
        self.assertEqual(genomic_log(text), (15, None))  # no duplicate line for the last load: none (load treats it as 0)
        self.write_expect(patients_sum=15, cross_partition_patients_index=3)
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds, logs=lambda c: text)
        self.assertEqual(self.failing(rep), [])

    def test_load_an_unreadable_log_is_inconclusive_and_a_log_without_the_line_fails(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds, logs=lambda c: None)
            self.assertEqual(self.gate(rep, "genomic.load"), {qa.INCONCLUSIVE})
            rep = self.run_release(hpds, logs=lambda c: "started")
        self.assertEqual(self.gate(rep, "genomic.load"), {qa.FAIL})

    # genomic.columns
    def test_columns_missing_or_unexpected_fail(self):
        self.write_expect(info_columns=["Gene_with_variant", "Variant_severity", "Variant_class"])
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds)
            self.assertEqual(self.failing(rep), [("genomic.columns", "INFO_COLUMN_LISTING")])
            self.assertIn("missing 1: Variant_class", self.rows(rep, "genomic.columns")[0]["detail"])
            self.write_expect(info_columns=["Gene_with_variant"])
            rep = self.run_release(hpds)
        self.assertIn("unexpected 1: Variant_severity", self.rows(rep, "genomic.columns")[0]["detail"])

    # genomic.presence
    def test_presence_zero_fails_and_the_groups_are_not_asked(self):
        with serve(variant(FakeRelease, variants=[])) as hpds:
            rep = self.run_release(hpds)
        self.assertIn(("genomic.presence", "3 gene(s) of the presence panel"), self.failing(rep))
        self.assertEqual(self.gate(rep, "genomic.groups"), {qa.SKIP})

    def test_the_presence_filter_is_the_union_of_the_panel_genes_in_one_bounded_filter(self):
        seen = []
        with serve(variant(FakeRelease, seen=seen)) as hpds:
            self.run_release(hpds)
        filters = [b["query"]["genomicFilters"] for _p, _h, b in seen if b["query"].get("genomicFilters")]
        self.assertIn([{"key": "Gene_with_variant", "values": ["GENE1", "GENE2", "GENE3"]}], filters)

    # genomic.groups
    def test_groups_fail_only_when_nothing_is_visible_and_the_index_is_large_enough(self):
        groups = {"phs000000.c1": {1, 2, 3}, "phs000000.c2": set(), "phs999999.c1": {3, 5, 6}}
        with serve(variant(FakeRelease, groups=groups)) as hpds:
            rep = self.run_release(hpds, extra=["--genomic-min-group", "2"])
            self.assertEqual(self.failing(rep), [("genomic.groups", "phs000000.c2")])
            rep = self.run_release(hpds, extra=["--genomic-min-group", "3"])
        row = next(r for r in self.rows(rep, "genomic.groups") if r["case"] == "phs000000.c2")
        self.assertEqual(self.failing(rep), [])
        self.assertEqual((row["status"], row["got"]), (qa.PASS, 0))
        self.assertIn("not failed", row["detail"])

    def test_an_answer_without_the_consents_map_is_inconclusive_and_not_a_pass(self):
        with serve(variant(FakeRelease, no_map=True)) as hpds:
            rep = self.run_release(hpds, extra=["--genomic-min-group", "1"])
        rows = self.rows(rep, "genomic.groups")
        self.assertEqual([r["status"] for r in rows], [qa.INCONCLUSIVE])
        self.assertIn("has no \\_consents\\ map", rows[0]["detail"])
        self.assertEqual(rep.exit_code(), 2)
        self.assertEqual({r["status"] for r in rep.grains["group"]}, {qa.INCONCLUSIVE})

    def test_an_answer_naming_none_of_the_expected_groups_is_inconclusive_with_the_counts(self):
        with serve(variant(FakeRelease, groups={"other.c1": {1}})) as hpds:
            rep = self.run_release(hpds, extra=["--genomic-min-group", "1"])
        rows = self.rows(rep, "genomic.groups")
        self.assertEqual([r["status"] for r in rows], [qa.INCONCLUSIVE])
        self.assertIn("no expected group is a value of", rows[0]["detail"])
        self.assertIn("0 value(s) returned, 3 group(s) expected", rows[0]["detail"])

    def test_a_partial_mismatch_skips_the_unmatched_and_still_fails_a_matched_empty_group(self):
        groups = {"phs000000.c1": set(), "phs999999.c1": {3, 5, 6}}  # c2 is not a value; c1 is, with nobody
        with serve(variant(FakeRelease, groups=groups)) as hpds:
            rep = self.run_release(hpds, extra=["--genomic-min-group", "2"])
        status = {r["case"]: r["status"] for r in self.rows(rep, "genomic.groups")}
        self.assertEqual(status, {"phs000000.c1": qa.FAIL, "phs000000.c2": qa.SKIP, "phs999999.c1": qa.PASS})

    def test_the_default_minimum_is_fifty(self):
        self.assertEqual(qa.parse(["--hpds", "h", "--store", "s"]).genomic_min_group, 50)
        groups = {"phs000000.c1": {1, 2, 3}, "phs000000.c2": set(), "phs999999.c1": {3, 5, 6}}
        with serve(variant(FakeRelease, groups=groups)) as hpds:
            rep = self.run_release(hpds)
        self.assertEqual(self.failing(rep), [])

    def test_a_group_that_is_not_a_consents_value_is_a_skip_with_the_reason(self):
        groups = {"phs000000.c1": {1, 2, 3}, "phs999999.c1": {3, 5, 6}}
        with serve(variant(FakeRelease, groups=groups)) as hpds:
            rep = self.run_release(hpds, extra=["--genomic-min-group", "1"])
        row = next(r for r in self.rows(rep, "genomic.groups") if r["case"] == "phs000000.c2")
        self.assertEqual(row["status"], qa.SKIP)
        self.assertIn("is not a value of", row["detail"])
        self.assertEqual(self.failing(rep), [])

    def test_visible_above_the_index_is_a_finding_with_its_count_and_a_shortfall_is_information(self):
        groups = {"phs000000.c1": {1, 2, 3}, "phs000000.c2": {3, 4}, "phs999999.c1": {3, 5, 6}}
        expect = {g: dict(e) for g, e in GROUP_EXPECT.items()}
        expect["phs000000.c1"]["index_patients"] = 2
        expect["phs999999.c1"]["index_patients"] = 5
        expect["phs999999.c1"]["left_out_samples"] = 1
        self.write_expect(groups=expect)
        with serve(variant(FakeRelease, groups=groups)) as hpds:
            rep = self.run_release(hpds)
        rows = {r["case"]: r for r in self.rows(rep, "genomic.groups")}
        self.assertEqual(self.failing(rep), [])
        self.assertIn("finding: 3 patients visible, 1 more than the 2", rows["phs000000.c1"]["detail"])
        self.assertIn("info: 1 patients of the index are not visible (index 5 - left out 1 - visible 3)", rows["phs999999.c1"]["detail"])

    def test_the_groups_are_asked_with_every_study_partition_and_the_global_one(self):
        seen = []
        with serve(variant(FakeRelease, seen=seen)) as hpds:
            self.run_release(hpds)
        asked = [b["query"] for _p, _h, b in seen if b["query"]["expectedResultType"] == "CATEGORICAL_CROSS_COUNT"]
        self.assertEqual(len(asked), 1)
        self.assertEqual(sorted(c["value"] for c in asked[0]["userConsents"]), ["global", "phs000000.c1", "phs000000.c2", "phs999999.c1"])
        self.assertEqual(asked[0]["phenotypicClause"]["conceptPath"], "\\_consents\\")

    # genomic.open
    def test_open_a_count_for_a_genomic_filter_fails_an_error_passes(self):
        with serve(variant(FakeRelease)) as hpds:
            with serve(FakeOpenGenomic) as opn:
                self.assertEqual(self.gate(self.run_release(hpds, opn), "genomic.open"), {qa.PASS})
            with serve(variant(FakeOpenGenomic, answer_with=(200, "42"))) as opn:
                rep = self.run_release(hpds, opn)
            self.assertEqual(self.gate(rep, "genomic.open"), {qa.FAIL})
            self.assertEqual(self.gate(self.run_release(hpds), "genomic.open"), {qa.SKIP})

    # time budgets
    def test_a_gating_query_over_its_budget_is_inconclusive_and_a_non_gating_one_is_a_skip(self):
        with serve(variant(FakeRelease, delay=0.4)) as hpds:
            rep = self.run_release(hpds, extra=["--genomic-budget", "0.15", "--genomic-grain-budget", "0.15"])
        self.assertEqual(self.gate(rep, "genomic.presence"), {qa.INCONCLUSIVE})
        self.assertEqual(self.gate(rep, "genomic.groups"), {qa.INCONCLUSIVE})
        self.assertEqual(rep.exit_code(), 2)
        for check in ("genomic.chromosome", "genomic.annotation"):
            self.assertTrue(self.gate(rep, check) <= {qa.SKIP, qa.PASS}, check)
        self.assertIn("over its time budget", self.rows(rep, "genomic.presence")[0]["detail"])

    def test_after_three_queries_over_budget_the_rest_of_a_scan_is_not_asked(self):
        class Slow:
            calls = 0

            def query(self, *a, **kw):
                self.calls += 1
                return None, "timed out"

        hpds = Slow()
        scan = qa.Scan(hpds, ["x"], 1.0)
        results = [scan.counts([{"key": "Gene_with_variant", "values": ["G"]}]) for _ in range(5)]
        self.assertEqual(hpds.calls, 3)  # the patients query of each of the first three; the variants of those were not asked either
        self.assertEqual([r["status"] for r in results], [qa.SKIP] * 5)
        self.assertIn("variants: not asked", results[0]["note"])
        self.assertIn("not asked: 3 earlier queries ran over", results[3]["note"])

    def test_every_genomic_row_that_asked_the_service_records_its_time(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds)
        for check in ("genomic.columns", "genomic.presence", "genomic.groups", "genomic.chromosome"):
            self.assertTrue(all("seconds" in r for r in self.rows(rep, check)), check)

    # non-gating
    def test_a_variant_count_error_is_a_skip_named_service_error_and_never_inconclusive(self):
        with serve(variant(FakeRelease, variant_status=500)) as hpds:
            rep = self.run_release(hpds)
        rows = self.rows(rep, "genomic.chromosome")
        self.assertEqual({r["status"] for r in rows}, {qa.SKIP})
        self.assertIn("service error (HTTP 500)", rows[0]["detail"])
        self.assertEqual(rep.exit_code(), 0)
        self.assertFalse([r for r in rep.results if r["check"].startswith("genomic.") and r["status"] == qa.INCONCLUSIVE])

    def test_the_full_scan_is_asked_for_only_with_its_flag(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds)
            self.assertFalse(self.rows(rep, "genomic.fullscan"))
            rep = self.run_release(hpds, extra=["--genomic-full-scan"])
        rows = {r["case"]: r for r in self.rows(rep, "genomic.fullscan")}
        self.assertEqual({r["status"] for r in rows.values()}, {qa.PASS})
        self.assertIn("Variant_severity=HIGH", rows)
        self.assertIn("panel gene GENE2", rows)
        self.assertIn("any annotated variant", rows)

    # a malformed expectations file is a reason, not a crash
    def test_every_kind_of_malformed_expect_file_is_inconclusive_with_the_reason(self):
        good = {"version": 1, "release": "r", "chromosomes": ["1"], "info_columns": ["a"], "batches": {"batch1": {"groups": ["g"], "patients": 1, "objects": None, "bytes": 5}},
                "groups": {"g": {"batch": "batch1", "index_samples": 1, "index_patients": 1, "left_out_samples": 0}}, "cross_partition_patients_index": 0, "patients_sum": 1, "definitions": {}}

        def edit(path, value):
            doc = json.loads(json.dumps(good))
            node = doc
            for k in path[:-1]:
                node = node[k]
            node[path[-1]] = value
            return doc

        cases = {"batch entry not an object": (["batches", "batch1"], 5), "batch groups not strings": (["batches", "batch1", "groups"], [1]),
                 "batch groups not a list": (["batches", "batch1", "groups"], "g"), "negative patients": (["batches", "batch1", "patients"], -1),
                 "patients a string": (["batches", "batch1", "patients"], "3"), "objects a string": (["batches", "batch1", "objects"], "7"),
                 "bytes negative": (["batches", "batch1", "bytes"], -2), "chromosomes not a list": (["chromosomes"], "1"), "chromosome a number": (["chromosomes"], [1]),
                 "info columns not strings": (["info_columns"], [None]), "group without batch": (["groups", "g", "batch"], None),
                 "group count a string": (["groups", "g", "index_patients"], "1"), "group entry a list": (["groups", "g"], []),
                 "cross a string": (["cross_partition_patients_index"], "0"), "sum negative": (["patients_sum"], -1), "sum a bool": (["patients_sum"], True),
                 "no groups": (["groups"], {}), "no batches": (["batches"], {})}
        for name, (path, value) in cases.items():
            with open(self.expect, "w") as f:
                json.dump(edit(path, value), f)
            got, why = qa.read_expect(self.expect)
            self.assertIsNone(got, name)
            self.assertIn("no usable", why, name)
            with serve(variant(FakeRelease)) as hpds:
                rep = self.run_release(hpds)  # no traceback: one INCONCLUSIVE row
            self.assertEqual(self.gate(rep, "genomic.expect"), {qa.INCONCLUSIVE}, name)
            self.assertEqual(self.failing(rep), [], name)
        with open(self.expect, "w") as f:
            json.dump(good, f)
        self.assertIsNotNone(qa.read_expect(self.expect)[0])

    def test_chromosome_names_are_normalised(self):
        self.write_expect(chromosomes=["chr1", "2", "chrX"])
        self.assertEqual(qa.read_expect(self.expect)[0]["chromosomes"], ["1", "2", "X"])

    # genomic.columns
    def test_a_listing_entry_without_a_string_key_is_left_out(self):
        listing = [{"key": "Gene_with_variant"}, {"key": None}, {"key": 3}, {"description": "x"}, "text", {"key": "Variant_severity"}]
        with serve(variant(FakeRelease, listing=listing)) as hpds:
            rep = self.run_release(hpds)
        self.assertEqual(self.gate(rep, "genomic.columns"), {qa.PASS})

    # the folder walk and the error status
    def test_a_file_that_goes_away_during_the_walk_is_not_counted_and_does_not_stop_the_scan(self):
        real = os.path.getsize

        def flaky(path):
            if path.endswith("variantStore.javabin") and "batch2" in path:
                raise FileNotFoundError(path)
            return real(path)

        with mock.patch.object(qa.os.path, "getsize", flaky):
            found = qa.scan_batches(self.all)
        self.assertEqual((found["batch1"]["objects"], found["batch2"]["objects"]), (2, 0))

    def test_open_an_error_status_with_a_numeric_body_is_not_a_count(self):
        with serve(variant(FakeRelease)) as hpds, serve(variant(FakeOpenGenomic, answer_with=(500, "42"))) as opn:
            rep = self.run_release(hpds, opn)
        self.assertEqual(self.gate(rep, "genomic.open"), {qa.PASS})
        self.assertIsNone(qa.Answer(403, "7", 0.1, 5).count())
        self.assertEqual(qa.Answer(200, "7", 0.1, 5).count(), 7)

    # budgets
    def test_the_budgets_must_be_above_zero(self):
        for flag in ("--genomic-budget", "--genomic-grain-budget", "--genomic-scan-budget"):
            for value in ("0", "-5"):
                with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                    qa.parse(["--hpds", "h", "--store", "s", flag, value])
        self.assertEqual(qa.parse(["--hpds", "h", "--store", "s"]).genomic_scan_budget, 1800.0)

    def test_when_the_total_budget_of_the_scans_is_spent_the_rest_is_a_skip_with_that_reason(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds, extra=["--genomic-scan-budget", "0.000001", "--genomic-full-scan"])
        for check in ("genomic.chromosome", "genomic.annotation", "genomic.fullscan"):
            rows = self.rows(rep, check)
            self.assertTrue(rows, check)
            self.assertEqual({r["status"] for r in rows}, {qa.SKIP}, check)
            self.assertIn("time budget of 1e-06 s for the non-gating queries is spent", rows[0]["detail"])
        self.assertEqual(self.gate(rep, "genomic.groups"), {qa.PASS})  # the gates are not part of it
        self.assertFalse([r for r in rep.results if r["check"].startswith("genomic.") and r["status"] == qa.INCONCLUSIVE])

    def test_a_scan_with_budget_left_counts_normally(self):
        scan = qa.Scan(mock.Mock(query=lambda *a, **k: (200, "4")), ["x"], 5.0, 100.0)
        self.assertIsNone(scan.spent())
        scan.started -= 200
        self.assertIn("is spent", scan.spent())

    # the release row and the interface
    def test_the_orphans_are_reported_from_the_fixtures_manifest_and_unknown_for_a_real_release(self):
        self.write_manifest(orphans=1)
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds)
            row = self.rows(rep, "genomic.release")[0]
            self.assertEqual((row["status"], row["got"], row["case"]), (qa.PASS, 1, genomic.CASE_NOT_IN_PHENO))
            rep = self.run_release(hpds, manifest=False)
        self.assertEqual(self.rows(rep, "genomic.release")[0]["status"], qa.SKIP)

    def test_an_unusable_expect_file_is_inconclusive_not_a_crash(self):
        with open(self.expect, "w") as f:
            f.write('{"version": 2}')
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds)
        self.assertEqual(self.gate(rep, "genomic.expect"), {qa.INCONCLUSIVE})
        self.assertEqual(rep.exit_code(), 2)

    # measure-only: a real release with no expectations file
    def run_measure(self, hpds, only=False, groups=None, store="default", logs=lambda c: RELEASE_LOG, extra=(), presence=None):
        """qa.run as `qa.py --genomic-dir <release>` with no --genomic-expect and no --genomic-manifest."""
        argv = ["--hpds", hpds, "--report-dir", os.path.join(self.tmp.name, "report"), "--sample", "2", "--genomic-dir", self.all, "--hpds-container", "picsure-local-hpds-dir",
                "--genomic-panel-presence", presence or self.presence, "--genomic-panel-chromosomes", self.chromosomes]
        if only:
            argv.append("--genomic-only")
        else:
            argv += ["--manifest", self.parts_manifest]
        if store == "default":
            argv += ["--store", self.store]
        elif store is not None:
            argv += ["--store", store]
        if groups is not None:
            self.groups = os.path.join(self.tmp.name, "groups.txt")
            with open(self.groups, "w") as f:
                f.write(groups)
            argv += ["--genomic-groups", self.groups]
        rep, _ = qa.run(qa.parse(argv + list(extra)), lambda n: None, lambda c: [f"JAVA_OPTS={JAVA_OPTS}"], logs, lambda c: {"running": True, "exit": 0})
        return rep

    def unpartitioned_store(self, consents=("phs000000.c1", "phs000000.c2", "phs123456.c1", "phs999999.c1"), meta=True):
        """One dataset directory (an older production dataset): allObservationsStore.javabin and a columnMeta.csv whose `\\_consents\\` row lists `consents`."""
        d = os.path.join(self.tmp.name, "one-dataset")
        os.makedirs(d, exist_ok=True)
        open(os.path.join(d, "allObservationsStore.javabin"), "w").close()
        if meta:
            with open(os.path.join(d, "columnMeta.csv"), "w", newline="") as f:
                w = csv.writer(f)
                w.writerow(["\\_consents\\", 8, 0, "true", "\u00b5".join(consents), "", "", 0, 10, 20, 7])
                w.writerow(["\\phs000000\\pht000001\\phv00000001\\Var 01\\", 8, 0, "false", "", 1.0, 9.0, 0, 10, 6, 3])
        return d

    def bodies(self, seen):
        return [b["query"] for _p, _h, b in seen if "query" in b and isinstance(b["query"], dict)]

    def test_measure_only_asks_everything_writes_the_five_csvs_and_compares_nothing(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_measure(hpds)
        self.assertEqual(self.failing(rep), [])
        self.assertEqual([r for r in rep.results if r["status"] == qa.INCONCLUSIVE], [])
        self.written(rep)
        out = os.listdir(os.path.join(self.tmp.name, "report"))
        for grain in ("release", "batch", "group", "chromosome", "annotation"):
            self.assertIn(f"genomic-{grain}.csv", out)
        release = {r["metric"]: r for r in self.csv("release")}
        self.assertEqual((release["genomic_patients_loaded"]["value"], release["genomic_duplicates_logged"]["value"], release["patients_with_presence_panel_variant"]["value"]),
                         ("16", "1", "6"))
        self.assertEqual(release["info_columns_returned"]["value"], "2")
        for metric in ("patients_sum_expected", "cross_partition_patients_index_expected", "batches_expected", "info_columns_expected"):
            self.assertEqual((release[metric]["value"], release[metric]["note"]), ("", qa.NO_EXPECT), metric)
        groups = {r["group"]: r for r in self.csv("group")}  # the study partitions of the store are the groups
        self.assertEqual({g: r["visible_patients"] for g, r in groups.items()}, {"phs000000.c1": "3", "phs000000.c2": "2", "phs999999.c1": "3"})
        for r in groups.values():
            self.assertEqual((r["batch"], r["index_samples"], r["index_patients"], r["left_out_samples"], r["status"]), ("", "", "", "", "PASS"))
        batch = {r["batch"]: r for r in self.csv("batch")}
        self.assertEqual((batch["batch1"]["patients_expected"], batch["batch1"]["objects_expected"], batch["batch1"]["bytes_expected"], batch["batch1"]["chromosome_folders"],
                          batch["batch1"]["status"]), ("", "", "", "2", "PASS"))
        self.assertTrue(self.csv("chromosome") and self.csv("annotation"))
        for check, case in (("genomic.load", genomic.CASE_LOADED), ("genomic.load", genomic.CASE_DUPLICATES), ("genomic.columns", "info_columns diff"),
                            ("genomic.groups", "group bounds"), ("genomic.batch", "expected patients, objects and bytes"), ("genomic.batch", "chromosome-folder set")):
            rows = [r for r in rep.results if r["check"] == check and r["case"] == case]
            self.assertEqual([(r["status"], r["detail"]) for r in rows], [(qa.SKIP, qa.NO_EXPECT)], (check, case))
        for check in ("genomic.load", "genomic.columns", "genomic.presence", "genomic.groups"):
            self.assertIn(qa.PASS, self.gate(rep, check), check)
        for check in ("genomic.patients", "genomic.variant_spec", "genomic.info", "genomic.combined", "genomic.consent"):
            self.assertEqual(self.gate(rep, check), {qa.SKIP}, check)
        self.assertEqual(qa.result_label(qa.parse(["--hpds", "h", "--store", "s", "--genomic-dir", "d"])), "phenotype + genomic, genomic measured, not compared")

    def test_measure_only_keeps_the_gates_that_need_no_expectations(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_measure(hpds, only=True, groups="phs000000.c1\n", logs=lambda c: "no load line")
            self.assertEqual({(r["check"], r["status"]) for r in rep.results if r["check"] == "genomic.load"}, {("genomic.load", qa.FAIL)})
            gene = os.path.join(self.tmp.name, "nogene.tsv")
            with open(gene, "w") as f:
                f.write("gene\nNOGENE\n")
            rep = self.run_measure(hpds, only=True, groups="phs000000.c1\n", presence=gene)
        self.assertEqual(self.gate(rep, "genomic.presence"), {qa.FAIL})
        self.assertEqual(rep.exit_code(), 1)

    def test_a_group_list_file_gives_the_groups_comments_and_blank_lines_ignored(self):
        text = "# the groups of the release\nphs000000.c1\n\nphs123456.c1  # not a value of the consents\n  phs999999.c1\n"
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_measure(hpds, only=True, groups=text, store=self.unpartitioned_store())
        self.written(rep)
        self.assertEqual(rep.exit_code(), 0)
        groups = {r["group"]: r for r in self.csv("group")}
        self.assertEqual(sorted(groups), ["phs000000.c1", "phs123456.c1", "phs999999.c1"])
        self.assertEqual((groups["phs000000.c1"]["visible_patients"], groups["phs999999.c1"]["visible_patients"], groups["phs123456.c1"]["visible_patients"]), ("3", "3", ""))
        self.assertEqual(groups["phs123456.c1"]["status"], qa.SKIP)
        self.assertIn("not a value", groups["phs123456.c1"]["note"])

    def test_genomic_only_with_an_unpartitioned_store_runs_no_other_layer(self):
        with serve(variant(FakeRelease)) as hpds, serve(FakeOpenGenomic) as opn:
            rep = self.run_measure(hpds, only=True, groups="phs000000.c1\nphs000000.c2\n", store=self.unpartitioned_store(), extra=["--open", opn])
        self.assertEqual(rep.exit_code(), 0)
        self.assertEqual(self.failing(rep), [])
        notes = [r for r in rep.results if not r["check"].startswith("genomic.")]
        self.assertEqual([(r["check"], r["case"], r["status"]) for r in notes], [("layers", "not run", qa.SKIP)])
        self.assertIn("not run: genomic only", notes[0]["detail"])
        self.assertEqual({r["status"] for r in self.rows(rep, "genomic.open")}, {qa.SKIP})
        self.assertFalse([r for r in rep.results if r["check"].startswith(("partition.", "open", "api", "dict", "stigvar", "global."))])
        self.assertNotIn("setup", {r["check"] for r in rep.results})

    def test_genomic_only_without_a_group_list_on_an_unpartitioned_store_the_groups_are_a_skip(self):
        with serve(variant(FakeRelease, partitions=lambda self, c: list(self.data) if "global" in c else FakeRelease.partitions(self, c))) as hpds:
            rep = self.run_measure(hpds, only=True, store=self.unpartitioned_store())
        self.assertEqual(rep.exit_code(), 0)
        self.assertEqual([(r["status"], r["detail"].split(" (")[0]) for r in self.rows(rep, "genomic.groups")], [(qa.SKIP, "no group list")])

    def test_genomic_only_without_a_store_is_refused_with_the_reason(self):
        err = io.StringIO()
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(err):
            qa.parse(["--hpds", "h", "--genomic-only", "--genomic-dir", "d"])
        self.assertIn("--store is required with --genomic-only", err.getvalue())
        self.assertIn("consents", err.getvalue())

    def consents_sent(self, seen):
        """The consents of every genomic query of a run, as sets of values: one set when they are all the same."""
        return {tuple(c["value"] for c in q["userConsents"]) for q in self.bodies(seen) if q.get("genomicFilters") is not None}

    def test_the_consents_of_genomic_only_on_a_partitioned_store_are_every_study_partition_and_the_global_one_not_the_group_list(self):
        seen = []
        with serve(variant(FakeRelease, seen=seen)) as hpds:
            rep = self.run_measure(hpds, only=True, groups="phs000000.c1\n")  # a one-group list: the consents do not shrink to it
        self.assertEqual(self.consents_sent(seen), {("phs000000.c1", "phs000000.c2", "phs999999.c1", "global")})
        row = self.rows(rep, "genomic.consents")[0]
        self.assertEqual((row["status"], row["detail"], row["got"]), (qa.PASS, "consents: 3 study partition(s) + global (global)", 4))
        self.written(rep)
        self.assertEqual({r["group"] for r in self.csv("group")}, {"phs000000.c1"})

    def test_the_consents_of_genomic_only_on_an_unpartitioned_store_are_its_consents_values_and_no_global_is_added(self):
        seen = []
        with serve(variant(FakeRelease, seen=seen)) as hpds:
            rep = self.run_measure(hpds, only=True, groups="phs000000.c1\n", store=self.unpartitioned_store())
        self.assertEqual(self.consents_sent(seen), {("phs000000.c1", "phs000000.c2", "phs123456.c1", "phs999999.c1")})
        row = self.rows(rep, "genomic.consents")[0]
        self.assertEqual((row["status"], row["detail"], row["got"]), (qa.PASS, "consents: 4 from store columnMeta.csv \\_consents\\ values", 4))

    def test_the_summary_and_the_scenario_name_the_source_and_the_number_of_consents(self):
        info = {}
        with serve(variant(FakeRelease)) as hpds:
            args = qa.parse(["--hpds", hpds, "--store", self.unpartitioned_store(), "--genomic-only", "--genomic-dir", self.all, "--genomic-panel-presence", self.presence,
                             "--genomic-panel-chromosomes", self.chromosomes, "--report-dir", os.path.join(self.tmp.name, "report"), "--hpds-container", "picsure-local-hpds-dir"])
            _rep, info = qa.run(args, lambda n: None, lambda c: [f"JAVA_OPTS={JAVA_OPTS}"], lambda c: RELEASE_LOG, lambda c: {"running": True, "exit": 0})
        self.assertEqual((info["consents"], info["consents_count"]), ("4 from store columnMeta.csv \\_consents\\ values", 4))

    def test_an_unpartitioned_store_with_a_columnmeta_csv_does_not_search_the_hpds(self):
        with serve(variant(FakeRelease)) as hpds:
            self.run_measure(hpds, only=True, groups="phs000000.c1\n", store=self.unpartitioned_store())
        self.assertEqual(FakeRelease.searched, [])

    def test_an_unpartitioned_store_with_no_columnmeta_csv_takes_the_consents_from_the_hpds_search(self):
        seen = []
        with serve(variant(FakeRelease, seen=seen)) as hpds:
            rep = self.run_measure(hpds, only=True, groups="phs000000.c1\n", store=self.unpartitioned_store(meta=False), extra=["--consents-as-filter"])
        self.assertEqual(FakeRelease.searched, ["\\_consents\\"])  # asked once, for exactly the consents concept
        self.assertEqual(rep.exit_code(), 0)
        values = ["phs000000.c1", "phs123456.c1", "phs999999.c1"]  # the exact key only: the other result that contains the term is ignored
        queries = [q for q in self.bodies(seen) if q.get("genomicFilters") is not None]
        self.assertTrue(queries)
        for q in queries:
            self.assertEqual(q["authorizationFilters"], [{"conceptPath": "\\_consents\\", "values": values}])
        row = self.rows(rep, "genomic.consents")[0]
        self.assertEqual((row["status"], row["detail"], row["got"]), (qa.PASS, "consents: 3 from HPDS search \\_consents\\ values", 3))

    def test_an_unpartitioned_store_whose_consents_cannot_be_read_is_inconclusive_and_asks_no_genomic_query(self):
        phenotypes = {"results": {"phenotypes": {"\\other\\_consents\\ copy": {"categorical": True, "categoryValues": ["x"]}}, "info": {}}}
        not_categorical = {"results": {"phenotypes": {"\\_consents\\": {"categorical": False, "categoryValues": ["x"]}}, "info": {}}}
        no_values = {"results": {"phenotypes": {"\\_consents\\": {"categorical": True, "categoryValues": []}}, "info": {}}}
        cases = {"no csv, search 500": ({"search_status": 500}, {"meta": False}), "key absent": ({"search_answer": phenotypes}, {"meta": False}),
                 "not categorical": ({"search_answer": not_categorical}, {"meta": False}), "no values": ({"search_answer": no_values}, {"meta": False}),
                 "csv with no consents values": ({}, {"consents": ()})}
        for name, (fake, store) in cases.items():
            FakeRelease.asked.clear()
            with serve(variant(FakeRelease, **fake)) as hpds:
                rep = self.run_measure(hpds, only=True, groups="phs000000.c1\n", store=self.unpartitioned_store(**store))
            self.assertEqual([(r["check"], r["status"]) for r in rep.results if r["check"] == "setup"], [("setup", qa.INCONCLUSIVE)], name)
            self.assertEqual(rep.exit_code(), 2, name)
            self.assertEqual(FakeRelease.asked, [], name)
            self.assertFalse(self.rows(rep, "genomic.consents"), name)

    def test_genomic_only_takes_the_groups_of_a_partitioned_store_when_no_list_is_given(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_measure(hpds, only=True, store=self.store)
        self.assertEqual({r["case"] for r in self.rows(rep, "genomic.groups") if r["status"] == qa.PASS}, {"phs000000.c1", "phs000000.c2", "phs999999.c1"})

    def test_an_unreadable_group_list_is_inconclusive_and_the_groups_cross_count_is_not_asked(self):
        for only in (True, False):
            FakeRelease.asked.clear()
            with serve(variant(FakeRelease)) as hpds:
                rep = self.run_measure(hpds, only=only, extra=["--genomic-groups", os.path.join(self.tmp.name, "missing.txt")])
            self.assertEqual([r["status"] for r in self.rows(rep, "genomic.groups")], [qa.INCONCLUSIVE], only)
            self.assertNotIn("CATEGORICAL_CROSS_COUNT", FakeRelease.asked, only)
            self.assertEqual(rep.exit_code(), 2, only)

    def test_a_group_list_with_only_comments_is_inconclusive_and_the_groups_cross_count_is_not_asked(self):
        FakeRelease.asked.clear()
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_measure(hpds, only=True, groups="# none yet\n\n")
        rows = self.rows(rep, "genomic.groups")
        self.assertEqual([r["status"] for r in rows], [qa.INCONCLUSIVE])
        self.assertIn("lists no group", rows[0]["detail"])
        self.assertNotIn("CATEGORICAL_CROSS_COUNT", FakeRelease.asked)
        self.assertEqual(rep.exit_code(), 2)

    def test_a_group_list_that_names_no_value_of_the_consents_is_inconclusive_not_a_skip(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_measure(hpds, only=True, groups="phs123456.c1\nphs123456.c2\n")
        rows = [r for r in self.rows(rep, "genomic.groups") if r["case"] == "CATEGORICAL_CROSS_COUNT"]
        self.assertEqual([r["status"] for r in rows], [qa.INCONCLUSIVE])
        self.assertIn("no listed group is a value", rows[0]["detail"])
        self.assertEqual(rep.exit_code(), 2)

    def test_measure_only_fails_when_no_patient_is_loaded(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_measure(hpds, logs=lambda c: "0 patient ids loaded from patient partitions")
        row = [r for r in self.rows(rep, "genomic.load") if r["case"] == "patients loaded"][0]
        self.assertEqual((row["status"], row["got"]), (qa.FAIL, 0))
        self.assertIn("0 patient ids loaded", row["detail"])
        self.assertEqual(rep.exit_code(), 1)
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_measure(hpds)
        self.assertEqual([r["status"] for r in self.rows(rep, "genomic.load") if r["case"] == "patients loaded"], [qa.PASS])

    def test_a_gating_service_error_in_measure_only_is_a_failure_and_a_non_zero_exit(self):
        for only in (True, False):
            with serve(variant(FakeRelease, answer=lambda self, body: self.reply(503, ""))) as hpds:
                rep = self.run_measure(hpds, only=only)
            self.assertEqual(self.gate(rep, "genomic.columns"), {qa.FAIL}, only)
            self.assertEqual(self.gate(rep, "genomic.presence"), {qa.FAIL}, only)
            self.assertNotIn(qa.PASS, {r["status"] for r in rep.results if r["check"] in ("genomic.columns", "genomic.presence")}, only)
            self.assertEqual(rep.exit_code(), 1, only)

    def test_the_genomic_queries_of_an_expect_run_and_a_measured_run_differ_only_in_the_groups_clause_values(self):
        def genomic_bodies(run):
            seen = []
            with serve(variant(FakeRelease, seen=seen)) as hpds:
                run(hpds)
            out = []
            for q in self.bodies(seen):
                if q.get("genomicFilters") is None:
                    continue
                q = json.loads(json.dumps(q))
                clause = q.get("phenotypicClause")
                if clause and clause.get("conceptPath") == "\\_consents\\":
                    clause["values"] = "<groups>"
                out.append(json.dumps(q))
            return out

        expect = genomic_bodies(lambda hpds: self.run_release(hpds))
        measured = genomic_bodies(lambda hpds: self.run_measure(hpds, groups="phs000000.c1\nphs123456.c1\n"))  # another group list than the expectations'
        self.assertTrue(expect)
        self.assertEqual(sorted(expect), sorted(measured))
        self.assertTrue([b for b in expect if "<groups>" in b])

    def test_the_default_request_body_is_what_it_was_before_the_consents_option(self):
        sent = []
        client = qa.Client("http://127.0.0.1:9")
        client.post = lambda path, body, timeout=60: sent.append(body) or (200, "1")
        clause = {"conceptPath": "\\_consents\\", "values": ["a"]}
        client.query(["x", "y"], clause, "CATEGORICAL_CROSS_COUNT", ["\\p\\"], [{"key": "Gene_with_variant", "values": ["G"]}])
        client.query(["x"])
        self.assertEqual(json.dumps(sent[0]), '{"query": {"userConsents": [{"value": "x"}, {"value": "y"}], "expectedResultType": "CATEGORICAL_CROSS_COUNT", '
                        '"phenotypicClause": {"conceptPath": "\\\\_consents\\\\", "values": ["a"]}, "select": ["\\\\p\\\\"], '
                        '"genomicFilters": [{"key": "Gene_with_variant", "values": ["G"]}]}}')
        self.assertEqual(json.dumps(sent[1]), '{"query": {"userConsents": [{"value": "x"}], "expectedResultType": "COUNT"}}')

    def test_with_expectations_the_groups_still_come_from_them_in_genomic_only(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_measure(hpds, only=True, extra=["--genomic-expect", self.expect])
        self.assertEqual(self.failing(rep), [])
        self.assertEqual(self.gate(rep, "genomic.groups"), {qa.PASS})
        self.assertFalse([r for r in rep.results if r["check"] == "genomic.groups" and r["case"] == "group bounds"])

    def test_consents_as_filter_sends_an_authorization_filter_and_no_user_consents(self):
        seen = []
        with serve(variant(FakeRelease, seen=seen)) as hpds:
            rep = self.run_measure(hpds, only=True, groups="phs000000.c1\nphs999999.c1\n", extra=["--consents-as-filter"])
        self.assertEqual(rep.exit_code(), 0)
        queries = [b["query"] for _p, _h, b in seen if "query" in b and isinstance(b["query"], dict)]
        self.assertTrue(queries)
        for q in queries:
            self.assertNotIn("userConsents", q)
            self.assertEqual(q["authorizationFilters"], [{"conceptPath": "\\_consents\\", "values": ["phs000000.c1", "phs000000.c2", "phs999999.c1", "global"]}])
        self.written(rep)
        self.assertEqual({r["group"]: r["visible_patients"] for r in self.csv("group")}, {"phs000000.c1": "3", "phs999999.c1": "3"})

    def test_without_the_flag_the_body_carries_user_consents_as_before(self):
        seen = []
        with serve(variant(FakeRelease, seen=seen)) as hpds:
            self.run_measure(hpds, only=True, groups="phs000000.c1\n")
        queries = self.bodies(seen)
        self.assertTrue(queries)
        for q in queries:
            self.assertNotIn("authorizationFilters", q)
            self.assertEqual(q["userConsents"], [{"value": c} for c in ("phs000000.c1", "phs000000.c2", "phs999999.c1", "global")])

    def test_the_options_belong_together(self):
        for argv in (["--genomic-expect", "e"], ["--genomic-full-scan"], ["--genomic-panel-presence", "p"], ["--genomic-groups", "g"],
                     ["--genomic-dir", "d", "--genomic-manifest", "m", "--genomic-full-scan"], ["--genomic-dir", "d", "--genomic-expect", "e", "--genomic-groups", "g"],
                     ["--genomic-dir", "d", "--genomic-manifest", "m", "--genomic-groups", "g"], ["--genomic-only"], ["--genomic-only", "--genomic-dir", "d", "--genomic-manifest", "m"],
                     ["--genomic-only", "--genomic-dir", "d", "--require", "dict"], ["--consents-as-filter"], ["--consents-as-filter", "--genomic-dir", "d"]):
            with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                qa.parse(["--hpds", "h", "--store", "s", *argv])
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):  # no --store without --genomic-only
            qa.parse(["--hpds", "h"])
        for argv in (["--genomic-dir", "d", "--genomic-expect", "e", "--genomic-full-scan"], ["--genomic-dir", "d", "--genomic-full-scan"],
                     ["--genomic-dir", "d", "--genomic-panel-presence", "p", "--genomic-groups", "g"], ["--genomic-only", "--genomic-dir", "d", "--consents-as-filter"]):
            args = qa.parse(["--hpds", "h", "--store", "s", *argv])
        self.assertTrue(args.consents_as_filter)
        self.assertTrue(qa.parse(["--hpds", "h", "--store", "s", "--genomic-dir", "d", "--genomic-only"]).genomic_only)

    def test_genomic_only_refuses_every_require_with_a_message_naming_it(self):
        err = io.StringIO()
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(err):
            qa.parse(["--hpds", "h", "--genomic-only", "--genomic-dir", "d", "--require", "open,dict"])
        self.assertIn("--require dict,open", err.getvalue())
        self.assertIn("--genomic-only", err.getvalue())

    def test_the_consents_as_filter_without_genomic_only_is_refused_with_a_message(self):
        err = io.StringIO()
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(err):
            qa.parse(["--hpds", "h", "--store", "s", "--genomic-dir", "d", "--consents-as-filter"])
        self.assertIn("--consents-as-filter is allowed only with --genomic-only", err.getvalue())

    def test_no_row_and_no_csv_names_a_patient(self):
        with serve(variant(FakeRelease)) as hpds:
            rep = self.run_release(hpds, extra=["--genomic-full-scan"])
        self.written(rep)
        text = json.dumps(rep.results)
        for name in os.listdir(os.path.join(self.tmp.name, "report")):
            with open(os.path.join(self.tmp.name, "report", name)) as f:
                text += f.read()
        self.assertNotIn("het", json.dumps(rep.grains))
        self.assertNotRegex(text, r"\b1006\b")


class OutcomeTest(unittest.TestCase):
    """The outcome rules of one genomic query."""

    def ans(self, code=200, text="5", seconds=1.0, budget=10.0):
        return qa.Answer(code, text, seconds, budget)

    def test_gating_over_budget_is_inconclusive_on_purpose(self):
        self.assertEqual(qa.outcome(True, self.ans(seconds=11), 5)[0], qa.INCONCLUSIVE)
        self.assertEqual(qa.outcome(True, self.ans(code=None, text="timed out", seconds=2), None)[0], qa.INCONCLUSIVE)
        self.assertIn("not a verdict", qa.outcome(True, self.ans(seconds=11), 5)[1])

    def test_non_gating_is_never_inconclusive_and_never_fails(self):
        for ans, value in ((self.ans(seconds=11), 5), (self.ans(code=None, text="timed out"), None), (self.ans(code=500, text=""), None), (self.ans(), None), (self.ans(), 5)):
            for ok in (True, False):
                self.assertIn(qa.outcome(False, ans, value, ok)[0], (qa.PASS, qa.SKIP))

    def test_non_gating_over_budget_and_service_error_are_skips_with_the_reason(self):
        self.assertEqual(qa.outcome(False, self.ans(seconds=11), 5)[0], qa.SKIP)
        self.assertIn("over its time budget", qa.outcome(False, self.ans(seconds=11), 5)[1])
        self.assertEqual(qa.outcome(False, self.ans(code=500, text=""), None), (qa.SKIP, "service error (HTTP 500)"))

    def test_gating_wrong_answers_fail_and_right_ones_pass(self):
        self.assertEqual(qa.outcome(True, self.ans(), 5)[0], qa.PASS)
        self.assertEqual(qa.outcome(True, self.ans(), 5, ok=False)[0], qa.FAIL)
        self.assertEqual(qa.outcome(True, self.ans(code=500, text=""), None)[0], qa.FAIL)

    def test_answers_parse_counts_and_variant_counts(self):
        self.assertEqual(self.ans(text=" 7\n").count(), 7)
        self.assertIsNone(self.ans(text="x").count())
        self.assertEqual(qa.variant_count(self.ans(text='{"count": 4}')), 4)
        self.assertEqual(qa.variant_count(self.ans(text='{"count": "0"}')), 0)
        self.assertIsNone(qa.variant_count(self.ans(code=500, text='{"count": 4}')))

    def test_panels_are_read_with_or_without_a_header(self):
        with tempfile.TemporaryDirectory() as d:
            a, b = os.path.join(d, "a.tsv"), os.path.join(d, "b.tsv")
            with open(a, "w") as f:
                f.write("# comment\ngene\tnote\nTTN\tx\n\nAPC\n")
            with open(b, "w") as f:
                f.write("chromosome\tgene\nX\tDMD\nchr2\tTTN\n10\tPTEN\n")
            self.assertEqual(qa.read_presence_panel(a), ["APC", "TTN"])
            self.assertEqual(qa.read_chromosome_panel(b), [("2", "TTN"), ("10", "PTEN"), ("X", "DMD")])

    def test_the_shipped_panels_have_a_gene_per_chromosome(self):
        presence = qa.read_presence_panel(os.path.join(STACK, "fixtures", "genomic-panel-presence.tsv"))
        panel = qa.read_chromosome_panel(os.path.join(STACK, "fixtures", "genomic-panel-chromosomes.tsv"))
        self.assertIn("TTN", presence)
        self.assertEqual([c for c, _ in panel], [str(i) for i in range(1, 23)] + ["X"])


def genomic_log(text):
    return qa.log_counts(text)


class ReleaseWiringTest(WiringBase):
    def test_dir_mode_serves_an_existing_folder_read_write(self):
        out = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k", "GENOMIC=dir", "GENOMIC_DIR=/data/g", "GENOMIC_EXPECT=/data/e.json", "GENOMIC_FULL_SCAN=1",
                       "GENOMIC_MIN_GROUP=20")
        self.assertIn('--genomic-dir "/data/g"', out)
        self.assertIn('--genomic-expect "/data/e.json"', out)
        self.assertRegex(out, r'--genomic-panel-presence "[^"]*/fixtures/genomic-panel-presence.tsv"')
        self.assertRegex(out, r'--genomic-panel-chromosomes "[^"]*/fixtures/genomic-panel-chromosomes.tsv"')
        self.assertIn("--genomic-full-scan", out)
        self.assertIn('--genomic-min-group "20"', out)
        self.assertNotIn("--genomic-manifest", out)
        prep = self.dry("_genomic-prepare", "DATASET=dir", "GENOMIC=dir", "GENOMIC_DIR=/data/g")
        self.assertIn('genomic.py check "/data/g"', prep)
        self.assertNotIn("genomic.py build", prep)
        env = subprocess.run(["make", "-C", self.stack, "--no-print-directory", "-pn", "help", "DATASET=dir", "GENOMIC=dir", "GENOMIC_DIR=/data/g"], capture_output=True, text=True, check=False).stdout
        self.assertRegex(env, r"(?m)^GENOMIC_ROOT := /data/g$")
        self.assertRegex(env, r"(?m)^GENOMIC_ACCESS := rw$")

    def test_dir_mode_needs_the_folder_and_a_partition_set(self):
        self.assertIn("GENOMIC_DIR", self.dry("help", "DATASET=dir", "GENOMIC=dir", ok=False))
        out = self.dry("qa", "GENOMIC=dir", "GENOMIC_DIR=/nonexistent", "GENOMIC_EXPECT=/e.json", ok=False)
        self.assertIn("needs DATASET=dir", out)

    def test_make_qa_in_dir_mode_without_the_expectations_passes_no_genomic_expect(self):
        out = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k", "GENOMIC=dir", "GENOMIC_DIR=/data/g", "GENOMIC_FULL_SCAN=1", "GENOMIC_BUDGET=30")
        self.assertIn('--genomic-dir "/data/g"', out)
        self.assertNotIn("--genomic-expect", out)
        for want in ("--genomic-panel-presence", "--genomic-panel-chromosomes", "--genomic-full-scan", '--genomic-budget "30"'):
            self.assertIn(want, out)
        for absent in ("--genomic-groups", "--genomic-only", "--consents-as-filter"):
            self.assertNotIn(absent, out)

    def test_make_qa_passes_the_group_list_genomic_only_and_the_consent_filter_when_set(self):
        out = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k", "GENOMIC=dir", "GENOMIC_DIR=/data/g", "GENOMIC_GROUPS=/data/groups.txt", "GENOMIC_ONLY=1",
                       "CONSENTS_AS_FILTER=1")
        for want in ('--genomic-groups "/data/groups.txt"', "--genomic-only", "--consents-as-filter"):
            self.assertIn(want, out)
        self.assertNotIn("--genomic-expect", out)

    def test_the_group_list_and_the_genomic_only_flags_need_the_dir_mode(self):
        for var in ("GENOMIC_GROUPS=/g.txt", "GENOMIC_ONLY=1", "CONSENTS_AS_FILTER=1"):
            out = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k", var, ok=False)
            self.assertIn("are for GENOMIC=dir", out)

    def test_make_qa_with_the_expectations_still_passes_them(self):
        out = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k", "GENOMIC=dir", "GENOMIC_DIR=/data/g", "GENOMIC_EXPECT=/data/e.json", "GENOMIC_BUDGET=30",
                       "GENOMIC_GRAIN_BUDGET=20", "GENOMIC_SCAN_BUDGET=600")
        for want in ('--genomic-dir "/data/g"', '--genomic-expect "/data/e.json"', "--genomic-panel-presence", "--genomic-panel-chromosomes", '--genomic-budget "30"',
                     '--genomic-grain-budget "20"', '--genomic-scan-budget "600"'):
            self.assertIn(want, out)

    def test_the_group_list_with_a_blank_is_refused(self):
        out = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k", "GENOMIC=dir", "GENOMIC_DIR=/data/g", "GENOMIC_GROUPS=a b", ok=False)
        self.assertIn("GENOMIC_GROUPS must not contain a blank or a quote", out)

    def test_a_blank_or_a_quote_in_the_paths_is_refused(self):
        for bad in ("/data/a b", "/data/a'b", '/data/a"b'):
            for var in ("GENOMIC_DIR", "GENOMIC_EXPECT", "GENOMIC_GROUPS"):
                args = {"GENOMIC_DIR": "/data/g", "GENOMIC_EXPECT": "/data/e.json", "GENOMIC_GROUPS": "/data/g.txt", var: bad}
                out = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k", "GENOMIC=dir", *[f"{k}={v}" for k, v in args.items()], ok=False)
                self.assertIn(f"{var} must not contain a blank or a quote", out, (var, bad))

    def test_the_default_dataset_dir_mode_is_still_the_fixture(self):
        out = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k")
        self.assertRegex(out, r'--genomic-manifest "[^"]*/work/genomic/fixture/genomic.json"')
        self.assertNotIn("--genomic-expect", out)

    def test_the_release_fixture_is_built_with_batches_a_shared_patient_and_an_orphan(self):
        out = self.dry("_genomic-prepare", "DATASET=dir", "GENOMIC=release", "GENOMIC_SPLIT_DIR=/split")
        self.assertIn("--folder-prefix batch --orphans 1 --twice 1", out)
        self.assertNotIn("--drop-group", out)
        gap = self.dry("_genomic-prepare", "DATASET=dir", "GENOMIC=release-gap", "GENOMIC_SPLIT_DIR=/split")
        self.assertIn("--drop-group auto", gap)
        q = self.dry("qa", "DATASET=dir", "HPDS_DIR=/a", "KEY_FILE=/k", "GENOMIC=release")
        self.assertRegex(q, r'--genomic-expect "[^"]*/work/genomic/release/genomic-expected.json"')
        self.assertRegex(q, r'--genomic-panel-presence "[^"]*/work/genomic/release/genomic-panel-presence.tsv"')
        self.assertIn('--genomic-min-group "1"', q)

    def test_the_genomic_scenario_target_runs_release_and_release_gap(self):
        with open(os.path.join(STACK, "Makefile")) as f:  # the recipe runs make recursively, so a dry run would run it
            text = f.read()
        recipe = text[text.index("\nqa-genomic:\n"):]
        recipe = recipe[: recipe.index("\n\n")]
        self.assertIn("for s in release release-gap; do", recipe)
        self.assertIn('genomic.py expect $$s "$(WORK)/report/qa-$$s/qa.json"', recipe)
        self.assertIn("OPEN=0", recipe)


if __name__ == "__main__":
    unittest.main()
