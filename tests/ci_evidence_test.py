"""Exercise the actual CI scope decision with local Git and Actions response fixtures."""
from contextlib import redirect_stdout
from io import StringIO
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from tools import ci_evidence as ci


HEAD, BASE, OLDER = "a" * 40, "b" * 40, "c" * 40
README = f":100644 100644 {BASE} {HEAD} M\tREADME.md"
SCOPE = "Check CI scope for refs/heads/main"
BUILD = [SCOPE, "Check production environment variables and public distribution",
         "Check bilingual responses and documentation screenshots"]
UI = [SCOPE, "Run frontend tests", "Build live and demo bundles", "Reject demo data in live JavaScript",
      "Check bilingual layouts in Chrome"]
GUARDS = ["Enforce Element Plus component guardrails and Tier-3 ratchet", "Enforce Design Tokens"]


def successful(name, steps):
    return {"name": name, "steps": [{"name": s, "status": "completed", "conclusion": "success"} for s in steps]}


def actions(repo, sha, *, reused=False):
    backend = [successful("build", BUILD + ["Compile main and test classes and package once"]),
               successful("boundaries", ["Reconcile every compiled test and smoke lane"]),
               successful("bytecode", ["Check bytecode and packaged boundaries", "Check all eight cycle graphs"])]
    backend += [successful("JUnit / " + name, ["Run compiled tests with this build's dependencies"])
                for name in ("control-1", "control-2", "other")]
    backend += [successful("Smoke / " + name, ["Run smoke tests"]) for name in (
        "Billing spool, prepaid wallets and managed keys", "Payments and operations", "Bailian, media and login",
        "Provider probes, Realtime and Batch")]
    if reused:
        backend = [successful("build", BUILD), successful("boundaries", ["Accept verified main results"]),
                   {"name": "smoke", "conclusion": "skipped"}]
    frontend = [successful("portal-fe", UI), successful("control-fe", UI + GUARDS)]
    if reused:
        frontend = [successful(app, [SCOPE, "Accept verified main results"]) for app in ("portal-fe", "control-fe")]
    pages = [] if repo["private"] else [successful("build", ["build"]), successful("deploy", ["deploy"])]
    common = dict(head_branch="main", head_sha=sha, status="completed", run_attempt=1, conclusion="success")
    runs, responses = [], {}
    for i, (filename, jobs) in enumerate((("backend-boundaries", backend), ("frontend-ci", frontend),
                                          ("pages", pages)), 101 if sha != OLDER else 201):
        run = dict(common, id=i, path=f".github/workflows/{filename}.yml", event="push",
                   repository=repo.copy(), head_repository=repo.copy())
        if not jobs:
            run["conclusion"] = "skipped"
        runs.append(run)
        responses[f"runs/{i}/jobs?filter=latest&per_page=100"] = {
            "total_count": len(jobs), "jobs": [{**common, "run_id": i, **job} for job in jobs]}
    responses[f"runs?event=push&branch=main&head_sha={sha}&per_page=100"] = {
        "total_count": len(runs), "workflow_runs": runs}
    return responses


class EvidenceTest(unittest.TestCase):
    def setUp(self):
        self.changes = README
        self.parents = {HEAD: BASE, BASE: OLDER}
        git = patch.object(ci, "git", side_effect=self.git)
        self.addCleanup(git.stop)
        git.start()
        self.push()

    def git(self, cmd, *args):
        if cmd == "rev-parse":
            return HEAD
        if cmd == "rev-list":
            sha = args[-1]
            return sha + " " + self.parents[sha]
        self.assertEqual("diff-tree", cmd)
        return self.changes

    def push(self, *, public=False, tag=None, reused=False):
        repo = dict(id=123, full_name="zooway-dev/zooway" if public else "example/project",
                    default_branch="main", fork=False, private=not public, visibility="public" if public else "private")
        ref = "refs/tags/" + tag if tag else "refs/heads/main"
        self.env = dict(GITHUB_EVENT_NAME="push", GITHUB_REPOSITORY=repo["full_name"], GITHUB_REPOSITORY_ID="123",
                        GITHUB_SERVER_URL="https://github.com", GITHUB_RUN_ATTEMPT="1", GITHUB_REF=ref,
                        GITHUB_REF_TYPE="tag" if tag else "branch", GITHUB_WORKFLOW_SHA=HEAD, GITHUB_SHA=HEAD)
        self.event = dict(ref=ref, after=HEAD, before="0" * 40 if tag else BASE, repository=repo,
                          created=bool(tag), deleted=False, forced=False)
        self.responses = actions(repo, HEAD if tag else BASE, reused=reused)
        self.runs = next(v for v in self.responses.values() if "workflow_runs" in v)["workflow_runs"]
        self.jobs = self.responses["runs/101/jobs?filter=latest&per_page=100"]["jobs"]

    def resolve(self):
        return ci.resolve(self.env, self.event, self.responses.__getitem__)

    def test_one_or_both_root_readmes_can_use_the_full_parent(self):
        zh = README.replace("README.md", "README.zh-CN.md")
        for self.changes in (README, zh, README + "\n" + zh):
            self.assertIn(BASE, self.resolve())

    def test_non_text_changes_never_consult_actions(self):
        self.responses.clear()
        for self.changes in ("", README + " ", README.replace("README", "docs/README"),
                             README.replace(" M\t", " D\t"), README.replace("100644", "120000", 1),
                             README + "\n:040000 040000 a b M\t.github"):
            with self.subTest(self.changes), self.assertRaises(ValueError):
                self.resolve()
        self.changes = README
        for self.parents[HEAD] in ("", BASE + " " + OLDER, OLDER):
            with self.assertRaises(ValueError):
                self.resolve()

    def test_readme_chain_rechecks_the_original_full_run_and_all_intermediate_results(self):
        self.push(reused=True)
        self.responses.update(actions(self.event["repository"], OLDER))
        self.assertIn(OLDER, self.resolve())
        self.runs[1]["conclusion"] = "failure"
        with self.assertRaises(ValueError):
            self.resolve()

    def test_guardrail_step_names_match_the_distribution(self):
        workflow = Path(__file__).resolve().parents[1] / ".github/workflows/frontend-ci.yml"
        steps = [line.strip() for line in workflow.read_text(encoding="utf-8").splitlines()]
        for name in GUARDS:
            self.assertEqual(1, steps.count("- name: " + name), name)

    def test_only_successful_control_guardrails_allow_reuse(self):
        for public, tag in ((False, None), (True, "v1.2.3")):
            for name in GUARDS:
                self.push(public=public, tag=tag)
                portal, control = self.responses["runs/102/jobs?filter=latest&per_page=100"]["jobs"]
                steps = control["steps"]
                step = next(s for s in steps if s["name"] == name)
                self.assertIn(HEAD if tag else BASE, self.resolve())
                for conclusion in ("skipped", "failure"):
                    with self.subTest(public=public, name=name, conclusion=conclusion), patch.dict(
                            step, conclusion=conclusion), self.assertRaises(ValueError):
                        self.resolve()
                steps.remove(step)
                with self.subTest(public=public, missing=name), self.assertRaises(ValueError):
                    self.resolve()
                portal["steps"].append(step)
                with self.subTest(public=public, misplaced=name), self.assertRaises(ValueError):
                    self.resolve()

    def test_public_tag_requires_full_ci_and_pages_at_the_exact_public_commit(self):
        self.push(public=True, tag="v1.2.3")
        self.assertIn(HEAD, self.resolve())
        for target, field, value in ((self.runs[0], "head_sha", BASE), (self.runs[2], "conclusion", "skipped"),
                                     (self.event["repository"], "private", True), (self.event, "created", False)):
            with patch.dict(target, {field: value}), self.assertRaises(ValueError):
                self.resolve()
        self.push(public=True, tag="v1.2.3", reused=True)
        with self.assertRaises(ValueError):
            self.resolve()
        for public, tag in ((False, "v1.2.3"), (True, "vlatest"), (True, "v1.2.3-rc.1")):
            self.push(public=public, tag=tag)
            with self.assertRaises(ValueError):
                self.resolve()

    def test_path_filtered_environment_workflow_must_also_pass_when_present(self):
        page = self.responses[f"runs?event=push&branch=main&head_sha={BASE}&per_page=100"]
        page["total_count"] += 1
        self.runs.append(dict(self.runs[0], id=104, path=".github/workflows/env-docs-check.yml"))
        job = dict(self.jobs[0], run_id=104, name="env-docs")
        self.responses["runs/104/jobs?filter=latest&per_page=100"] = {"total_count": 1, "jobs": [job]}
        self.assertIn(BASE, self.resolve())
        job["conclusion"] = "skipped"
        with self.assertRaises(ValueError):
            self.resolve()

    def test_untrusted_source_or_incomplete_run_falls_back(self):
        run = self.runs[0]
        for target, values in (
            (self.env, dict(GITHUB_EVENT_NAME="pull_request", GITHUB_WORKFLOW_SHA=BASE, GITHUB_REPOSITORY_ID="9",
                            GITHUB_RUN_ATTEMPT="2", GITHUB_SHA=BASE)),
            (self.event, dict(forced=True, deleted=True, before=OLDER)),
            (self.event["repository"], dict(fork=True)),
            (run, dict(event="workflow_dispatch", head_branch="feature", head_sha=HEAD, status="in_progress",
                       path=".github/workflows/other.yml", run_attempt=2, conclusion="cancelled")),
            (run["repository"], dict(id=999)), (run["head_repository"], dict(full_name="other/repo")),
            (self.jobs[0], dict(run_id=987, run_attempt=2, head_sha=HEAD, conclusion="skipped")),
            (self.jobs[0]["steps"][0], dict(name="Check CI scope for refs/tags/main")),
            (self.jobs[1]["steps"][0], dict(conclusion="skipped")),
            (self.jobs[-1], dict(steps=[])),
        ):
            for key, value in values.items():
                with self.subTest(key, value=value), patch.dict(target, {key: value}), self.assertRaises(ValueError):
                    self.resolve()

    def test_missing_duplicate_or_truncated_result_is_not_a_proof(self):
        for page in self.responses.values():
            key = "workflow_runs" if "workflow_runs" in page else "jobs"
            if not page[key]:
                continue
            rows = page[key]
            for replacement in (rows[:-1], rows + [rows[0]]):
                with patch.dict(page, {key: replacement, "total_count": len(replacement)}), self.assertRaises(ValueError):
                    self.resolve()
            with patch.dict(page, {"total_count": 101}), self.assertRaises(ValueError):
                self.resolve()

    def test_api_failure_never_writes_a_skip_output(self):
        with TemporaryDirectory() as directory:
            event, output = Path(directory) / "event", Path(directory) / "output"
            event.write_text(json.dumps(self.event), encoding="utf-8")
            env = dict(self.env, GITHUB_EVENT_PATH=str(event), GITHUB_OUTPUT=str(output))
            with patch.dict(os.environ, env), redirect_stdout(StringIO()):
                with patch.object(ci, "api", side_effect=subprocess.TimeoutExpired("gh", 20)):
                    ci.main()
                self.assertFalse(output.exists())
                with patch.object(ci, "api", side_effect=lambda _, path, deadline: self.responses[path]):
                    ci.main()
                self.assertIn("reuse=true", output.read_text(encoding="utf-8").splitlines())
