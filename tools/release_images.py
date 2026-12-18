"""Tag and promote the four public GHCR images from the release workflow."""
import hashlib
import os
import subprocess
import sys

IMAGES = {"app": "zooway", "gateway": "zooway-gateway", "protocol": "zooway-protocol", "control": "zooway-control"}
REGISTRY = "ghcr.io/zooway-dev/"
IMAGETOOLS = ("docker", "buildx", "imagetools")


def stable_version(tag):
    parts = tag.removeprefix("v").split(".")
    if tag.startswith("v") and len(parts) == 3 and all(
        p.isascii() and p.isdigit() and (p == "0" or not p.startswith("0")) for p in parts
    ):
        return tuple(map(int, parts))
    return None


def image_tags(event, ref, manual):
    tag = ref if event == "push" else manual or "edge"
    if not (tag.isascii() and 1 <= len(tag) <= 128 and all(c.isalnum() or c in "._-" for c in tag)):
        raise ValueError("Expected one valid Docker tag")
    if event == "workflow_dispatch":
        if tag != "edge" and not (tag.startswith("preview-") and tag[8:]):
            raise ValueError("Manual builds require edge or preview-<name>")
    elif event != "push" or not tag.startswith("v") or tag == "vlatest":
        raise ValueError("Expected a non-reserved v* Git tag")
    return [tag, tag[1:]] if stable_version(tag) else [tag]


def inspect_digest(ref, *, allow_missing=False):
    # --raw returns the registry manifest bytes, including for a single-platform image.
    result = subprocess.run([*IMAGETOOLS, "inspect", "--raw", ref], capture_output=True, check=False)
    if result.returncode:
        error = result.stderr.decode(errors="replace").strip()
        # A registry/auth failure must not be treated as a first release.
        if allow_missing and ("manifest unknown" in error.lower() or error.endswith(f"{ref}: not found")):
            return None
        raise RuntimeError(f"Cannot inspect {ref}: {error}")
    return "sha256:" + hashlib.sha256(result.stdout).hexdigest()


def set_latest(repo, digest):
    subprocess.run([*IMAGETOOLS, "create", "--prefer-index=false", "-t", repo + ":latest", repo + "@" + digest],
                   check=True)
    if inspect_digest(repo + ":latest") != digest:
        raise RuntimeError(f"Digest mismatch after updating {repo}:latest")


def promote(tag, digests):
    version = stable_version(tag)
    if not version:
        raise ValueError("Only a stable Git tag can promote latest")
    previous = {}
    for role, name in IMAGES.items():
        repo = REGISTRY + name
        for alias in (tag, tag[1:]):
            if inspect_digest(f"{repo}:{alias}") != digests[role]:
                raise RuntimeError(f"Build digest does not match {repo}:{alias}")
        previous[repo] = inspect_digest(repo + ":latest", allow_missing=True)

    subprocess.run(["git", "fetch", "--tags", "--force", "origin"], check=True)
    tags = subprocess.check_output(["git", "tag", "-l", "v*"], text=True).splitlines()
    if any((stable_version(t) or ()) > version for t in tags):
        print(f"Skipping latest for {tag} because a newer release exists.")
        return

    # GHCR has no transaction across packages. A failed write can also have lost its acknowledgement.
    attempted = []
    try:
        for role, name in IMAGES.items():
            repo = REGISTRY + name
            if previous[repo] != digests[role]:
                attempted.append(repo)
                set_latest(repo, digests[role])
                print(f"Verified {repo}:latest at {digests[role]}")
    except (RuntimeError, subprocess.CalledProcessError):
        for repo in reversed(attempted):
            if previous[repo] is None:
                # Deleting a shared manifest could also remove the versioned tags.
                print(f"::error::No previous {repo}:latest. Check this tag and rerun promotion before announcing.")
                continue
            try:
                set_latest(repo, previous[repo])
                print(f"Restored {repo}:latest at {previous[repo]}")
            except (RuntimeError, subprocess.CalledProcessError):
                print(f"::error::Restore {repo}:latest to {previous[repo]} manually.")
        raise


def main(command):
    if os.environ.get("GITHUB_REPOSITORY") != "zooway-dev/zooway":
        raise ValueError("Image publishing is restricted to the public repository")
    tags = image_tags(os.environ["GITHUB_EVENT_NAME"], os.environ["GITHUB_REF_NAME"], os.getenv("MANUAL_TAG"))
    if command == "tags":
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
            for role, name in IMAGES.items():
                print(f"{role}_tags<<EOF", *(f"{REGISTRY}{name}:{tag}" for tag in tags), "EOF", sep="\n", file=out)
            print(f"is_stable={str(len(tags) == 2).lower()}", file=out)
    elif command == "promote":
        promote(tags[0], {role: os.environ[role.upper() + "_DIGEST"] for role in IMAGES})
    else:
        raise ValueError("Expected tags or promote")


if __name__ == "__main__":
    main(sys.argv[1])
