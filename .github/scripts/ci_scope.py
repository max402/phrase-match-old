#!/usr/bin/env python3
"""Pick the CI jobs a change needs, and judge their results in one required check.

    ci_scope.py select   which jobs run, from the files changed since main (GITHUB_OUTPUT)
    ci_scope.py gate     fail unless every selected job passed (reads NEEDS_JSON)

Selection follows what each suite really reads. Anything unrecognised runs everything, so a
new folder is over-tested until it gets a rule, never silently untested.
"""
import json
import os
import subprocess
import sys

JOBS = ("web", "contract", "backend", "macos", "ios", "android", "smoke")

# First match wins. A trailing "/" is a folder prefix; anything else is an exact path.
RULES = (
    # The PR template and the root ignore file configure the workflow but no
    # suite reads them; each selects no component job on its own.
    (".github/pull_request_template.md", ()),
    (".gitignore", ()),
    (".github/", JOBS),
    ("contract/", JOBS),                 # every suite validates against the shared contract
    ("web/", ("web",)),
    ("backend/", ("backend", "smoke")),
    ("compose.yaml", ("backend", "smoke")),
    ("scripts/poc-smoke.sh", ("smoke",)),
    ("scripts/poc-smoke.py", ("smoke",)),
    # The Android backend-acceptance scenario is a hook of the disposable harness, but
    # everything it verifies needs the emulator: CI / Android runs the case and its
    # fake-subprocess tests, so both paths select that job.
    ("scripts/android-backend-acceptance.py", ("android",)),
    ("scripts/tests/test_android_backend_acceptance.py", ("android",)),
    ("scripts/", ()),                    # diagnostics; no job runs them
    ("macos/", ("macos", "ios")),        # the iOS project builds the macos Swift package
    ("ios/", ("ios",)),
    ("android/", ("android",)),
    ("docs/", ()),
    ("coordination/", ()),
)


def jobs_for(path):
    for pattern, jobs in RULES:
        if path == pattern or (pattern.endswith("/") and path.startswith(pattern)):
            return set(jobs)
    if "/" not in path and path.endswith(".md"):
        return set()
    return set(JOBS)


def select(paths, everything=False):
    if everything or not paths:
        return set(JOBS)
    return set().union(*(jobs_for(p) for p in paths))


def changed_paths(base="origin/main"):
    def git(*args):
        return subprocess.run(("git",) + args, check=True, capture_output=True, text=True).stdout
    fork = git("merge-base", base, "HEAD").strip()
    # --no-renames: a file moved between folders counts for both.
    return [p for p in git("diff", "--name-only", "--no-renames", "-z", fork, "HEAD").split("\0") if p]


def gate(needs):
    """-> problems. A job may be skipped only when the selection left it out."""
    scope = needs.get("scope") or {}
    if scope.get("result") != "success":
        return ["scope: %s" % (scope.get("result") or "missing")]
    outputs = scope.get("outputs") or {}
    problems = []
    for job in JOBS:
        wanted = outputs.get(job)
        result = (needs.get(job) or {}).get("result") or "missing"
        if wanted not in ("true", "false"):
            problems.append("%s: no selection" % job)
        elif result != ("success" if wanted == "true" else "skipped"):
            problems.append("%s: %s" % (job, result))
    for job, need in needs.items():
        if job != "scope" and job not in JOBS and need.get("result") != "success":
            problems.append("%s: %s" % (job, need.get("result")))
    return problems


def main(argv):
    if argv == ["select"]:
        on_main = os.environ.get("GITHUB_REF") == "refs/heads/main"
        paths = [] if on_main else changed_paths()
        chosen = select(paths, everything=on_main)
        lines = ["%s=%s" % (job, "true" if job in chosen else "false") for job in JOBS]
        print("%s changed file(s)" % ("all: main," if on_main else len(paths)))
        print("\n".join(lines))
        if os.environ.get("GITHUB_OUTPUT"):
            with open(os.environ["GITHUB_OUTPUT"], "a") as out:
                out.write("\n".join(lines) + "\n")
        return 0
    if argv == ["gate"]:
        problems = gate(json.loads(os.environ["NEEDS_JSON"]))
        for problem in problems:
            print("::error::%s" % problem)
        print("CI Gate: %s" % ("failed" if problems else "every selected job passed"))
        return 1 if problems else 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
