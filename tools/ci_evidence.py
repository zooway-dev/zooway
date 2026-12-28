"""Reuse only complete main push results. An absent output always selects the full suite."""
import json
import os
from pathlib import Path
import subprocess
import time

from tools.release_images import stable_version


PUBLIC = "zooway-dev/zooway"
BACKEND = ".github/workflows/backend-boundaries.yml"
FRONTEND = ".github/workflows/frontend-ci.yml"
PAGES = ".github/workflows/pages.yml"
ENV_DOCS = ".github/workflows/env-docs-check.yml"
MAIN = "refs/heads/main"
# The Actions step name includes the actual ref. head_branch alone also matches a tag named main.
SCOPE = "Check CI scope for " + MAIN
REUSED = "Accept verified main results"
APPS = {"portal-fe", "control-fe"}
BACKEND_JOBS = {
    "build", "boundaries", "bytecode", "JUnit / control-1", "JUnit / control-2", "JUnit / other",
    "Smoke / Billing spool, prepaid wallets and managed keys", "Smoke / Provider probes, Realtime and Batch",
    "Smoke / Payments and operations", "Smoke / Bailian, media and login",
}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def git(*args):
    # A trailing space in a filename must never turn it into README.md.
    return subprocess.check_output(["git", *args], timeout=5, stderr=subprocess.PIPE).decode().rstrip("\n")


def readme_parent(sha):
    # Compare complete Git trees. A root directory entry covers its entire subtree, including
    # workflows, build inputs, lockfiles and test code. Do not rely on truncated push payloads.
    parents = git("rev-list", "-1", "--parents", sha).split()
    require(len(parents) == 2, "missing or ambiguous parent")
    parent = parents[1]
    changes = git("diff-tree", "--no-renames", "--no-commit-id", "--ignore-submodules=none", parent, sha)
    require(changes, "empty change")
    for line in changes.splitlines():
        metadata, _, path = line.partition("\t")
        require(metadata.startswith(":100644 100644 ") and metadata.endswith(" M")
                and path in {"README.md", "README.zh-CN.md"}, "change outside root README text")
    return parent


def api(repo, endpoint, deadline):
    remaining = deadline - time.monotonic()
    require(remaining > 0, "evidence lookup timed out")
    result = subprocess.run(["gh", "api", "--hostname", "github.com", f"repos/{repo}/actions/{endpoint}"],
                            capture_output=True, check=True, timeout=remaining)
    return json.loads(result.stdout)


def complete_page(response, key):
    rows = response[key]
    require(rows and response["total_count"] == len(rows) <= 100, "missing or paginated evidence")
    return rows


def main_runs(repo, sha, get):
    response = get(f"runs?event=push&branch=main&head_sha={sha}&per_page=100")
    runs = {}
    expected = {BACKEND, FRONTEND, PAGES}
    for run in complete_page(response, "workflow_runs"):
        path = run["path"]
        for source in (run["repository"], run["head_repository"]):
            require(all(source[k] == repo[k] for k in ("id", "full_name", "private")), "different repository")
        require(run["event"] == "push" and run["head_branch"] == "main" and run["head_sha"] == sha
                and run["run_attempt"] == 1 and run["status"] == "completed", "untrusted or incomplete run")
        require(path not in runs and type(run["id"]) is int and run["id"] > 0
                and run["id"] not in runs.values(), "ambiguous workflow run")
        # Pages is intentionally disabled outside the public project. The environment workflow
        # is path-filtered, but the backend always runs its strict check as well.
        disabled = path == PAGES and repo["full_name"] != PUBLIC
        require(run["conclusion"] == ("skipped" if disabled else "success"), "previous CI not green")
        runs[path] = run["id"]
    require(set(runs) - {ENV_DOCS} == expected, "missing or unknown workflow")
    return runs


def passed_jobs(run_id, sha, get, *, allow_skips=False):
    response = get(f"runs/{run_id}/jobs?filter=latest&per_page=100")
    jobs = {}
    for job in complete_page(response, "jobs"):
        require(job["run_id"] == run_id and job["run_attempt"] == 1 and job["head_sha"] == sha
                and job["head_branch"] == "main" and job["status"] == "completed", "job identity mismatch")
        if allow_skips and job["conclusion"] == "skipped":
            continue
        name = job["name"]
        require(job["conclusion"] == "success" and name not in jobs, "job missing, repeated or failed")
        jobs[name] = {step["name"] for step in job["steps"]
                      if step["status"] == "completed" and step["conclusion"] == "success"}
    return jobs


def full_main(repo, sha, runs, get):
    if repo["full_name"] == PUBLIC:
        require(passed_jobs(runs[PAGES], sha, get).keys() == {"build", "deploy"}, "incomplete Pages")
    if ENV_DOCS in runs:
        require(passed_jobs(runs[ENV_DOCS], sha, get).keys() == {"env-docs"}, "incomplete environment check")
    frontend = passed_jobs(runs[FRONTEND], sha, get)
    require(frontend.keys() == APPS and all(SCOPE in steps for steps in frontend.values()), "frontend source")
    reused = all(REUSED in steps for steps in frontend.values())
    backend = passed_jobs(runs[BACKEND], sha, get, allow_skips=reused)
    require({SCOPE, "Check production environment variables and public distribution",
             "Check bilingual responses and documentation screenshots"} <= backend["build"], "backend source")
    if reused:
        # Walk past a verified README run only. A skipped matrix has no per-shard results.
        require(backend.keys() == {"build", "boundaries"} and REUSED in backend["boundaries"], "partial reuse")
        return False
    ui_steps = {"Run frontend tests", "Build live and demo bundles", "Reject demo data in live JavaScript",
                "Check bilingual layouts in Chrome"}
    require(all(ui_steps <= steps and REUSED not in steps for steps in frontend.values()), "incomplete frontend")
    require({"Enforce Element Plus component guardrails and Tier-3 ratchet", "Enforce Design Tokens"}
            <= frontend["control-fe"], "missing frontend guardrails")
    require(backend.keys() == BACKEND_JOBS and "Compile main and test classes and package once" in backend["build"],
            "incomplete backend")
    for name, steps in backend.items():
        if name.startswith("Smoke / "):
            require("Run smoke tests" in steps, "missing smoke run")
        if name.startswith("JUnit / "):
            require("Run compiled tests with this build's dependencies" in steps, "missing JUnit run")
    require({"Check bytecode and packaged boundaries", "Check all eight cycle graphs"} <= backend["bytecode"],
            "missing bytecode or cycle checks")
    require("Reconcile every compiled test and smoke lane" in backend["boundaries"]
            and REUSED not in backend["boundaries"], "missing reconciliation")
    return True


def resolve(env, event, get):
    repo, sha, ref = event["repository"], env["GITHUB_SHA"], env["GITHUB_REF"]
    require(env["GITHUB_SERVER_URL"] == "https://github.com" and env["GITHUB_EVENT_NAME"] == "push"
            and env["GITHUB_RUN_ATTEMPT"] == "1"
            and event["forced"] is False and event["deleted"] is False and event["ref"] == ref, "not a fresh push")
    require(repo["full_name"] == env["GITHUB_REPOSITORY"] and str(repo["id"]) == env["GITHUB_REPOSITORY_ID"]
            and repo["fork"] is False and repo["default_branch"] == "main", "repository mismatch")
    require(len(sha) == 40 and sha == event["after"] == env["GITHUB_WORKFLOW_SHA"] == git("rev-parse", "HEAD"),
            "checkout or workflow SHA mismatch")
    if ref == MAIN:
        candidate = readme_parent(sha)
        require(env["GITHUB_REF_TYPE"] == "branch" and event["created"] is False
                and event["before"] == candidate, "not a single main commit")
    else:
        require(repo["full_name"] == PUBLIC and repo["private"] is False and repo["visibility"] == "public"
                and env["GITHUB_REF_TYPE"] == "tag"
                and ref.startswith("refs/tags/") and stable_version(ref.removeprefix("refs/tags/"))
                and event["created"] is True and event["before"] == "0" * 40, "not a new public release tag")
        candidate = sha

    # Bound work on consecutive README pushes (frontend checkout depth 5). Never follow a
    # README chain for a release: the full main suite must have run at the tagged SHA itself.
    for _ in range(4):
        runs = main_runs(repo, candidate, get)
        if full_main(repo, candidate, runs, get):
            url = "https://github.com/" + repo["full_name"] + "/actions/runs/"
            return (f"Reusing main {candidate} · [backend]({url}{runs[BACKEND]}) "
                    f"· [frontend]({url}{runs[FRONTEND]})")
        require(ref == MAIN, "release needs full results on the exact SHA")
        candidate = readme_parent(candidate)
    raise ValueError("no recent full run")


def main():
    deadline = time.monotonic() + 20
    try:
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
        evidence = resolve(os.environ, event, lambda path: api(os.environ["GITHUB_REPOSITORY"], path, deadline))
    except (KeyError, TypeError, AttributeError, ValueError, OSError, subprocess.SubprocessError) as error:
        # Never print the token, response body or untrusted event fields.
        reason = str(error) if type(error) is ValueError else type(error).__name__
        print("Full CI:", reason)
        return
    print(evidence)
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print("evidence=" + evidence, "reuse=true", sep="\n", file=output)


if __name__ == "__main__":
    main()
