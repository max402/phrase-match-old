#!/usr/bin/env python3
"""Confirm the named migration tests executed and passed in fresh Gradle XML.

    python3 .github/scripts/check-migration-tests.py <gradle-test-results-dir>

The CI / Backend job runs this directly after its Gradle test step, against
``backend/build/test-results/test``. Gradle rewrites that directory on every
test task run, so the XML read here belongs to the run that just finished —
nothing from an earlier run of a different runner can be mistaken for it.

The named cases are the vector migration's clean-install and upgrade cases
(#146) in ``app.phrasematch.storage.CardStoreIntegrationTest``. For each one
this script requires exactly one ``<testcase>`` — identified by its
``classname`` and by its name with Gradle's trailing ``()`` stripped — that
carries no ``<skipped>``, ``<failure>`` or ``<error>`` child.

Exit 0 only when every named case passed. A missing or empty results
directory, a missing suite or case, a skipped case, a failed or errored case,
and a duplicated case all exit nonzero with a ``::error::`` line naming the
reason: a green Gradle step alone does not distinguish a suite that ran and
passed from one that was skipped, filtered out, or never executed.

Offline tests for this checker:

    python3 -m unittest discover -s .github/scripts -p test_check_migration_tests.py
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET

# The named migration tests. Gradle records a JUnit XML testcase name for a
# Kotlin method with a trailing "()" — ``cleanDatabaseInstallsVector()`` —
# so matching strips that suffix from the recorded name before comparing.
MIGRATION_TEST_CLASS = "app.phrasematch.storage.CardStoreIntegrationTest"
NAMED_MIGRATION_TESTS = (
    # #146's clean-install case: a blank database migrated by every shipped
    # migration, with the vector extension installed by V2.
    "cleanDatabaseInstallsVector",
    # #146's upgrade case: a database left at V1, brought current by the
    # shipped migrations with its cards and history preserved.
    "vectorMigrationPreservesExistingCardsAndHistory",
)


def bare_name(recorded):
    """The recorded testcase name without Gradle's trailing ``()``."""
    return recorded[:-2] if recorded.endswith("()") else recorded


def case_records(results_dir):
    """-> (list of (suite_name, case_name, problem) for every named case,
    list of load problems) over every TEST-*.xml in the directory.

    A case with no problem child is recorded with problem ``None``; a
    ``<skipped>``, ``<failure>`` or ``<error>`` child is recorded with the
    matching problem name. Matching is on the testcase's ``classname``
    attribute, falling back to its testsuite's ``name`` attribute when the
    testcase carries none, and on the testcase name with Gradle's trailing
    ``()`` stripped.
    """
    records = []
    problems = []
    for path in sorted(glob.glob(os.path.join(results_dir, "TEST-*.xml"))):
        try:
            tree = ET.parse(path)
        except (ET.ParseError, OSError) as error:
            problems.append("%s: unreadable XML (%s)" % (path, error))
            continue
        root = tree.getroot()
        suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
        for suite in suites:
            suite_name = suite.get("name") or ""
            for case in suite.findall("testcase"):
                classname = case.get("classname") or suite_name
                if classname != MIGRATION_TEST_CLASS:
                    continue
                case_name = bare_name(case.get("name") or "")
                if case_name not in NAMED_MIGRATION_TESTS:
                    continue
                for child in case:
                    if child.tag in ("skipped", "failure", "error"):
                        records.append((suite_name, case_name, child.tag))
                        break
                else:
                    records.append((suite_name, case_name, None))
    return records, problems


def check(results_dir):
    """-> (exit status, list of output lines)."""
    out = []
    if not os.path.isdir(results_dir):
        out.append("::error::no test results directory: %s" % results_dir)
        return 1, out
    xml_files = glob.glob(os.path.join(results_dir, "TEST-*.xml"))
    if not xml_files:
        out.append(
            "::error::%s holds no TEST-*.xml; the named migration tests cannot have "
            "executed in an empty results directory" % results_dir
        )
        return 1, out

    records, problems = case_records(results_dir)
    for problem in problems:
        out.append("::error::%s" % problem)

    ok = True
    for case_name in NAMED_MIGRATION_TESTS:
        matches = [record for record in records if record[1] == case_name]
        if not matches:
            out.append("::error::%s.%s does not appear in any test result" % (MIGRATION_TEST_CLASS, case_name))
            ok = False
            continue
        if len(matches) > 1:
            out.append(
                "::error::%s appears %d times across the results; exactly one executed "
                "case is expected" % (case_name, len(matches))
            )
            ok = False
            continue
        _suite_name, _case_name, problem = matches[0]
        if problem is None:
            out.append("✔ migration-test %s (0ms)" % case_name)
        else:
            out.append("::error::%s is recorded as %s, not as an executed pass" % (case_name, problem))
            ok = False

    return (0 if ok and not problems else 1), out


def main(argv):
    if len(argv) != 2:
        print("usage: check-migration-tests.py <gradle-test-results-dir>", file=sys.stderr)
        return 2
    status, out = check(argv[1])
    for line in out:
        print(line)
    return status


if __name__ == "__main__":
    sys.exit(main(sys.argv))