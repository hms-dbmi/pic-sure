#!/usr/bin/env python3
"""Writes the global partition of a synthetic dataset: `_global-allConcepts.csv`, from the merged allConcepts file the dataset was generated as.

usage: gen-global.py [--no-root] INPUT_FILE OUTPUT_FILE        (same bytes on every run)

The patients and their consents are read from the `\\_consents\\` rows of INPUT_FILE the way the splitter reads them. The file holds, per patient
with a consent, the rows of the concepts a release's global partition has: `\\_consents\\`, the root `\\_studies_consents\\`, `\\_studies_consents\\<study>\\`,
`\\_studies_consents\\<study>\\<consent>\\`, `\\_source_subject_id\\` and `\\_source_sample_id\\` (made-up ids). --no-root leaves the root out, which is what a
release whose global partition lost it looks like (the QA check global.studies_consents must fail it).
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import datagen  # noqa: E402
import pheno  # noqa: E402


def main(argv):
    root = "--no-root" not in argv
    args = [a for a in argv[1:] if a != "--no-root"]
    if len(args) != 2:
        sys.stderr.write(__doc__)
        return 2
    consents = pheno.route_combined(pheno.read_rows(args[0])).consents
    rows = datagen.generate_global(consents, root)
    datagen.write(args[1], rows)
    print("gen-global: %d rows, %d patients%s -> %s" % (len(rows), len(consents), "" if root else " (no root)", args[1]))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
