#!/usr/bin/env python3
"""Judges the qa report of one `make qa-global` scenario: did the QA battery come out as that scenario expects? Standard library only.

  global_expect.py root     QA_JSON   the global partition has the root `\\_studies_consents\\`: every global.studies_consents case PASSes and nothing
                                      in the report FAILs (exit 0 of qa.py)
  global_expect.py no-root  QA_JSON   the root is missing: global.studies_consents FAILs on the root case only (it names the root), the rest of that
                                      check is not a failure, and no other check FAILs (exit 1 of qa.py, caused by that one case)

Exit 0 when the report is as expected, else 1 with why on stderr.
"""
import json
import sys

CHECK = "global.studies_consents"
ROOT = "\\_studies_consents\\"
SCENARIOS = ("root", "no-root")


def expect(scenario, report):
    """(ok, why) for the parsed qa.json of a run of that scenario."""
    if scenario not in SCENARIOS:
        return False, "unknown scenario %s (one of %s)" % (scenario, ", ".join(SCENARIOS))
    rows = report.get("results") or []
    mine = [r for r in rows if r["check"] == CHECK]
    failing = [r for r in rows if r["status"] == "FAIL"]
    exit_code = (report.get("summary") or {}).get("exit")
    if not mine:
        return False, "the report has no %s case: the run had no global partition" % CHECK
    if scenario == "root":
        bad = [r for r in mine if r["status"] != "PASS"]
        if bad:
            return False, "%d %s case(s) are not PASS: %s" % (len(bad), CHECK, "; ".join("%s %s" % (r["status"], r["case"]) for r in bad[:3]))
        if failing or exit_code != 0:
            return False, "with the root the run is not clean (exit %s): %s" % (exit_code, "; ".join("%s %s" % (r["check"], r["case"]) for r in failing[:3]) or "no FAIL row")
        return True, ""
    root_fails = [r for r in mine if r["status"] == "FAIL"]
    if len(root_fails) != 1 or ROOT not in root_fails[0]["case"] or ROOT not in root_fails[0]["detail"]:
        return False, "%s should FAIL on the root case only, it has %d FAIL row(s): %s" % (CHECK, len(root_fails), "; ".join(r["case"] for r in root_fails[:3]) or "none")
    others = [r for r in failing if r is not root_fails[0]]
    if others:
        return False, "no other check may FAIL without the root: %s" % "; ".join("%s %s" % (r["check"], r["case"]) for r in others[:3])
    if exit_code != 1:
        return False, "without the root qa.py must exit 1, summary.exit is %s" % exit_code
    return True, ""


def main(argv):
    if len(argv) != 3:
        sys.stderr.write(__doc__)
        return 2
    try:
        with open(argv[2], encoding="utf-8") as f:
            report = json.load(f)
    except (OSError, ValueError) as e:
        sys.stderr.write("cannot read %s: %s\n" % (argv[2], e))
        return 1
    ok, why = expect(argv[1], report)
    if not ok:
        sys.stderr.write("scenario %s did not come out as expected: %s\n" % (argv[1], why))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
