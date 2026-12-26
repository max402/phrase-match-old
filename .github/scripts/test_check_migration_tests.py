#!/usr/bin/env python3
"""Offline tests for .github/scripts/check-migration-tests.py.

Run from the repository root:

    python3 -m unittest discover -s .github/scripts -p test_check_migration_tests.py

Each test builds a temporary results directory holding hand-written Gradle
JUnit XML, runs the real checker against it, and asserts on its exit status
and output lines. No Gradle, no JVM and no Docker are needed. The skipped
and empty cases pin GH-173's acceptance criterion that an empty or skipped
migration test result fails the CI assertion, not only a failed one.
"""

import os
import subprocess
import sys
import tempfile
import unittest

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
CHECKER = os.path.join(SCRIPT_DIR, "check-migration-tests.py")

TEST_CLASS = "app.phrasematch.storage.CardStoreIntegrationTest"
CLEAN_CASE = "cleanDatabaseInstallsVector"
UPGRADE_CASE = "vectorMigrationPreservesExistingCardsAndHistory"


def passing_suite():
    """The XML of a run where both named cases executed and passed, in the
    format Gradle really writes: a Kotlin method's testcase name carries a
    trailing ``()``."""
    return (
        '<testsuite name="%s" tests="3" failures="0" skipped="0" errors="0">'
        '  <testcase name="%s()" classname="%s" time="1.2"/>'
        '  <testcase name="%s()" classname="%s" time="3.4"/>'
        '  <testcase name="a normalized lookup resolves the seed card()" classname="%s" time="0.1"/>'
        "</testsuite>" % (TEST_CLASS, CLEAN_CASE, TEST_CLASS, UPGRADE_CASE, TEST_CLASS, TEST_CLASS)
    )


def run_checker(results_dir):
    proc = subprocess.run(
        [sys.executable, CHECKER, results_dir], capture_output=True, text=True
    )
    return proc.returncode, proc.stdout + proc.stderr


class CheckMigrationTestsTest(unittest.TestCase):
    def run_with(self, files):
        """Write {filename: xml} into a fresh directory and check it."""
        directory = tempfile.mkdtemp(prefix="check-migration-tests.")
        for name, content in files.items():
            path = os.path.join(directory, name)
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(content)
        return run_checker(directory)

    def test_both_named_cases_passing_exit_zero(self):
        status, output = self.run_with({"TEST-%s.xml" % TEST_CLASS: passing_suite()})
        self.assertEqual(status, 0, output)
        self.assertIn("✔ migration-test %s" % CLEAN_CASE, output)
        self.assertIn("✔ migration-test %s" % UPGRADE_CASE, output)
        self.assertNotIn("::error::", output)

    def test_missing_results_directory_fails(self):
        missing = os.path.join(tempfile.mkdtemp(prefix="check-migration-tests."), "absent")
        status, output = run_checker(missing)
        self.assertEqual(status, 1)
        self.assertIn("no test results directory", output)

    def test_empty_results_directory_fails(self):
        # AC3: an empty result fails the assertion — nothing executed.
        status, output = self.run_with({})
        self.assertEqual(status, 1)
        self.assertIn("holds no TEST-*.xml", output)

    def test_only_unrelated_results_fail(self):
        status, output = self.run_with(
            {
                "TEST-app.phrasematch.storage.OtherTest.xml": (
                    '<testsuite name="app.phrasematch.storage.OtherTest" tests="1">'
                    '  <testcase name="some unrelated case" classname="app.phrasematch.storage.OtherTest"/>'
                    "</testsuite>"
                )
            }
        )
        self.assertEqual(status, 1)
        self.assertIn("%s does not appear" % CLEAN_CASE, output)
        self.assertIn("%s does not appear" % UPGRADE_CASE, output)

    def test_named_case_missing_from_an_otherwise_passing_suite_fails(self):
        xml = (
            '<testsuite name="%s" tests="2">'
            '  <testcase name="%s()" classname="%s" time="1.2"/>'
            "</testsuite>" % (TEST_CLASS, CLEAN_CASE, TEST_CLASS)
        )
        status, output = self.run_with({"TEST-%s.xml" % TEST_CLASS: xml})
        self.assertEqual(status, 1)
        self.assertIn("%s does not appear" % UPGRADE_CASE, output)
        self.assertIn("✔ migration-test %s" % CLEAN_CASE, output)

    def test_skipped_clean_case_fails(self):
        # AC3: a skipped migration test result fails the assertion.
        xml = (
            '<testsuite name="%s" tests="2" skipped="1">'
            '  <testcase name="%s()" classname="%s" time="0.0"><skipped/></testcase>'
            '  <testcase name="%s()" classname="%s" time="3.4"/>'
            "</testsuite>" % (TEST_CLASS, CLEAN_CASE, TEST_CLASS, UPGRADE_CASE, TEST_CLASS)
        )
        status, output = self.run_with({"TEST-%s.xml" % TEST_CLASS: xml})
        self.assertEqual(status, 1)
        self.assertIn("%s is recorded as skipped" % CLEAN_CASE, output)

    def test_skipped_upgrade_case_fails(self):
        xml = (
            '<testsuite name="%s" tests="2" skipped="1">'
            '  <testcase name="%s()" classname="%s" time="1.2"/>'
            '  <testcase name="%s()" classname="%s" time="0.0"><skipped/></testcase>'
            "</testsuite>" % (TEST_CLASS, CLEAN_CASE, TEST_CLASS, UPGRADE_CASE, TEST_CLASS)
        )
        status, output = self.run_with({"TEST-%s.xml" % TEST_CLASS: xml})
        self.assertEqual(status, 1)
        self.assertIn("%s is recorded as skipped" % UPGRADE_CASE, output)

    def test_failed_case_fails(self):
        xml = (
            '<testsuite name="%s" tests="2" failures="1">'
            '  <testcase name="%s()" classname="%s" time="1.2">'
            "    <failure message=\"boom\">stack</failure>"
            "  </testcase>"
            '  <testcase name="%s()" classname="%s" time="3.4"/>'
            "</testsuite>" % (TEST_CLASS, CLEAN_CASE, TEST_CLASS, UPGRADE_CASE, TEST_CLASS)
        )
        status, output = self.run_with({"TEST-%s.xml" % TEST_CLASS: xml})
        self.assertEqual(status, 1)
        self.assertIn("%s is recorded as failure" % CLEAN_CASE, output)

    def test_errored_case_fails(self):
        xml = (
            '<testsuite name="%s" tests="2" errors="1">'
            '  <testcase name="%s()" classname="%s" time="1.2"/>'
            '  <testcase name="%s()" classname="%s" time="0.0">'
            "    <error message=\"boom\">stack</error>"
            "  </testcase>"
            "</testsuite>" % (TEST_CLASS, CLEAN_CASE, TEST_CLASS, UPGRADE_CASE, TEST_CLASS)
        )
        status, output = self.run_with({"TEST-%s.xml" % TEST_CLASS: xml})
        self.assertEqual(status, 1)
        self.assertIn("%s is recorded as error" % UPGRADE_CASE, output)

    def test_duplicated_case_fails(self):
        # The same case recorded twice is not one executed pass.
        status, output = self.run_with(
            {
                "TEST-%s.xml" % TEST_CLASS: passing_suite(),
                "TEST-%s-copy.xml" % TEST_CLASS: passing_suite(),
            }
        )
        self.assertEqual(status, 1)
        self.assertIn("%s appears 2 times" % CLEAN_CASE, output)
        self.assertIn("%s appears 2 times" % UPGRADE_CASE, output)

    def test_name_without_the_parentheses_suffix_also_matches(self):
        # Gradle records a Kotlin method's name with a trailing "()", and the
        # checker strips it; a plain name matches the same way.
        xml = passing_suite().replace(
            'name="%s()"' % CLEAN_CASE, 'name="%s"' % CLEAN_CASE
        ).replace('name="%s()"' % UPGRADE_CASE, 'name="%s"' % UPGRADE_CASE)
        status, output = self.run_with({"TEST-%s.xml" % TEST_CLASS: xml})
        self.assertEqual(status, 0, output)
        self.assertIn("✔ migration-test %s" % CLEAN_CASE, output)
        self.assertIn("✔ migration-test %s" % UPGRADE_CASE, output)

    def test_wrong_classname_does_not_match(self):
        xml = passing_suite().replace(TEST_CLASS, "app.phrasematch.storage.OtherTest")
        status, output = self.run_with({"TEST-app.phrasematch.storage.OtherTest.xml": xml})
        self.assertEqual(status, 1)
        self.assertIn("%s does not appear" % CLEAN_CASE, output)

    def test_unreadable_xml_fails(self):
        status, output = self.run_with(
            {
                "TEST-%s.xml" % TEST_CLASS: passing_suite(),
                "TEST-broken.xml": "<testsuite name=",
            }
        )
        self.assertEqual(status, 1)
        self.assertIn("unreadable XML", output)
        # The readable suite still reports its passing cases; the failure
        # comes from the unreadable file as well.
        self.assertIn("✔ migration-test %s" % CLEAN_CASE, output)

    def test_usage_error_without_arguments(self):
        proc = subprocess.run([sys.executable, CHECKER], capture_output=True, text=True)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("usage:", proc.stderr)


if __name__ == "__main__":
    unittest.main()