import os
import re
import unittest

import ci_scope

HERE = os.path.dirname(os.path.abspath(__file__))


def needs(selected, **results):
    chosen = set(selected)
    out = {"scope": {"result": "success",
                     "outputs": {j: "true" if j in chosen else "false" for j in ci_scope.JOBS}},
           "workflows": {"result": "success"}}
    for job in ci_scope.JOBS:
        out[job] = {"result": results.get(job, "success" if job in chosen else "skipped")}
    return out


class SelectTest(unittest.TestCase):
    def test_each_folder_selects_the_suites_that_read_it(self):
        for path, want in {
            "backend/src/main/kotlin/A.kt": {"backend", "smoke"},
            "compose.yaml": {"backend", "smoke"},
            "scripts/poc-smoke.py": {"smoke"},
            "scripts/android-backend-acceptance.py": {"android"},
            "scripts/tests/test_android_backend_acceptance.py": {"android"},
            "scripts/live/evaluate.py": set(),
            "web/server.mjs": {"web"},
            "ios/PhraseMatch/App.swift": {"ios"},
            "macos/Package.swift": {"macos", "ios"},
            "docs/plan/x.md": set(),
            "README.md": set(),
            "android/app/build.gradle.kts": {"android"},
            "android/scripts/test.sh": {"android"},
            "android/README.md": {"android"},
        }.items():
            self.assertEqual(ci_scope.select([path]), want, path)

    # AC1: the android selection, with the every earlier first-match rule
    # re-asserted around it so the android/ prefix cannot hide an exception:
    # .github/ and contract/ still select everything (android included), and
    # the docs/ and top-level-markdown exclusions still hold.
    def test_android_paths(self):
        for path, want in {
            "android/app/build.gradle.kts": {"android"},
            "android/app/src/test/kotlin/dev/phrasematch/android/BootstrapTest.kt": {"android"},
            ".github/workflows/ci.yml": set(ci_scope.JOBS),
            "contract/card.schema.json": set(ci_scope.JOBS),
            "docs/plan/x.md": set(),
            "docs/plan/android-notes.md": set(),
            "README.md": set(),
        }.items():
            self.assertEqual(ci_scope.select([path]), want, path)
        self.assertIn("android", ci_scope.JOBS)
        # A mixed change is still the union: android comes along with the rest.
        self.assertEqual(ci_scope.select(["android/a.kt", "web/b.mjs"]), {"android", "web"})

    def test_shared_unknown_and_empty_changes_run_everything(self):
        for paths in (["contract/card.schema.json"], [".github/workflows/ci.yml"],
                      ["newthing/x"], ["backendish/x"], []):
            self.assertEqual(ci_scope.select(paths), set(ci_scope.JOBS), paths)
        self.assertEqual(ci_scope.select(["README.md"], everything=True), set(ci_scope.JOBS))

    def test_pull_request_template_selects_no_component_jobs(self):
        self.assertEqual(ci_scope.select([".github/pull_request_template.md"]), set())

    def test_gitignore_selects_no_component_jobs(self):
        self.assertEqual(ci_scope.select([".gitignore"]), set())

    def test_exempt_paths_do_not_hide_component_changes(self):
        self.assertEqual(
            ci_scope.select([".github/pull_request_template.md", ".gitignore",
                             "web/e2e/lookup.spec.mjs"]),
            {"web"},
        )

    def test_a_mixed_change_is_the_union(self):
        self.assertEqual(ci_scope.select(["web/a.mjs", "ios/b.swift", "docs/c.md"]), {"web", "ios"})


class GateTest(unittest.TestCase):
    def test_passes_when_selected_jobs_pass_and_the_rest_are_skipped(self):
        self.assertEqual(ci_scope.gate(needs(["backend", "smoke"])), [])
        self.assertEqual(ci_scope.gate(needs([])), [])

    def test_a_selected_job_that_did_not_succeed_fails(self):
        for result in ("failure", "cancelled", "skipped"):
            self.assertEqual(ci_scope.gate(needs(["ios"], ios=result)), ["ios: " + result])

    # AC2: the selected/unselected android result is judged like every other
    # job: a selected success and an unselected skip pass; a selected
    # failure, cancellation or skip fails.
    def test_android_selection_results(self):
        self.assertEqual(ci_scope.gate(needs(["android"])), [])
        self.assertEqual(ci_scope.gate(needs([])), [])
        for result in ("failure", "cancelled", "skipped"):
            self.assertEqual(ci_scope.gate(needs(["android"], android=result)),
                             ["android: " + result])

    def test_a_broken_selection_fails(self):
        self.assertEqual(ci_scope.gate({"scope": {"result": "failure"}}), ["scope: failure"])
        self.assertTrue(ci_scope.gate({"scope": {"result": "success", "outputs": {}}}))

    def test_an_always_on_job_must_pass(self):
        doc = needs([])
        doc["workflows"]["result"] = "failure"
        self.assertEqual(ci_scope.gate(doc), ["workflows: failure"])


class WorkflowTest(unittest.TestCase):
    def test_the_workflow_wires_every_job(self):
        with open(os.path.join(HERE, "..", "workflows", "ci.yml")) as f:
            text = f.read()
        jobs = set(re.findall(r"^  ([a-z_]+):$", text.split("\njobs:\n", 1)[1], re.M))
        self.assertEqual(jobs, set(ci_scope.JOBS) | {"scope", "workflows", "gate"})
        gated = re.search(r"^  gate:\n(?:    .*\n)*?    needs: \[(.*)\]", text, re.M).group(1)
        self.assertEqual({j.strip() for j in gated.split(",")}, jobs - {"gate"})
        for job in ci_scope.JOBS:
            self.assertIn("needs.scope.outputs.%s == 'true'" % job, text)
            self.assertIn("%s: ${{ steps.select.outputs.%s }}" % (job, job), text)

    # AC7: the CI / Android job carries its acceleration prerequisite, runs
    # the existing ownership-aware full-suite driver, reports both fresh
    # result directories, and uploads its reports only on failure.
    def test_the_android_job_wires_its_prerequisites(self):
        with open(os.path.join(HERE, "..", "workflows", "ci.yml")) as f:
            text = f.read()
        android_job = text.split("\n  android:\n", 1)[1].split("\n  workflows:\n", 1)[0]
        self.assertIn("timeout-minutes: 40", android_job)
        self.assertIn("/dev/kvm", android_job)
        self.assertIn("-accel-check", android_job)
        self.assertIn("android/scripts/test.sh all", android_job)
        self.assertIn("report-android-tests.py", android_job)
        self.assertIn("if: failure()", android_job)
        self.assertIn("actions/upload-artifact@v4", android_job)
        self.assertIn("emulator-", android_job)

    # AC3/AC4/AC5/AC6 of GH-157 as wiring: the job runs the scenario's own unit
    # fixtures, then owns a second, token-scoped emulator lifetime for the
    # real-backend scenario — ordinary suite first (its reporter reads the report
    # directory the scenario clears), scenario after — reports the scenario's
    # evidence even when the scenario failed, and guarantees a stop that only this
    # job's launch token can authorize.
    def test_the_android_job_wires_the_backend_scenario(self):
        with open(os.path.join(HERE, "..", "workflows", "ci.yml")) as f:
            text = f.read()
        android_job = text.split("\n  android:\n", 1)[1].split("\n  workflows:\n", 1)[0]

        def step_block(name):
            return android_job.split("- name: %s\n" % name, 1)[1].split("- name: ", 1)[0]

        self.assertIn("scripts/tests -p test_android_backend_acceptance.py -v", android_job)
        self.assertIn("./scripts/poc-smoke.sh scripts/android-backend-acceptance.py", android_job)
        self.assertIn("report-smoke.py", android_job)
        self.assertIn("bash android/scripts/emulator.sh start", android_job)
        self.assertIn("bash android/scripts/emulator.sh stop", android_job)

        # The ordinary suite and its reporter run before the scenario, which
        # replaces the connected-report directory; the scenario is the one that
        # names an emulator serial, and the suite still runs with none.
        order = [
            android_job.index("android/scripts/test.sh all"),
            android_job.index("Report Android test results"),
            android_job.index("scripts/poc-smoke.sh scripts/android-backend-acceptance.py"),
        ]
        self.assertEqual(sorted(order), order)
        self.assertIn("env -u ANDROID_SERIAL bash android/scripts/test.sh all", android_job)
        self.assertIn("ANDROID_SERIAL=emulator-5554", step_block("Start the emulator the backend scenario owns"))

        stop = step_block("Stop the emulator the backend scenario owns")
        self.assertIn("if: always()", stop)
        self.assertIn('token="${PHRASEMATCH_BACKEND_SCENARIO_TOKEN:-}"', stop)
        self.assertIn("nothing to stop", stop)
        self.assertIn("if: always()", step_block("Report the backend scenario evidence"))


if __name__ == "__main__":
    unittest.main()
