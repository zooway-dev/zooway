"""Exercise the release workflow without contacting Git, Docker or a registry."""
import hashlib
import io
import os
import subprocess
import tempfile
import unittest
from contextlib import ExitStack, redirect_stdout
from pathlib import Path
from unittest.mock import patch

from tools import release_images as release


class ReleaseImages(unittest.TestCase):
    def test_only_git_releases_own_version_tags(self):
        self.assertEqual(["v0.0.1", "0.0.1"], release.image_tags("push", "v0.0.1", None))
        for tag in ("v01.2.3", "v1.2.3.", "v1.2.3-rc.1"):
            self.assertEqual([tag], release.image_tags("push", tag, None))
        for tag in ("edge", "preview-123"):
            self.assertEqual([tag], release.image_tags("workflow_dispatch", "main", tag))
        for tag in ("latest", "vlatest", "v0.0.1", "0.0.1", "preview-", "edge,other", "preview-x\nlatest"):
            with self.assertRaises(ValueError, msg=tag):
                release.image_tags("workflow_dispatch", "main", tag)
        for tag in ("vlatest", "v0.0.1,latest", "v1/name"):
            with self.assertRaises(ValueError, msg=tag):
                release.image_tags("push", tag, None)
        with patch.dict(os.environ, GITHUB_REPOSITORY="private/example"), self.assertRaises(ValueError):
            release.main("promote")

    def setUp(self):
        self.refs = {}
        self.digests = {}
        self.writes = []
        self.fail_on = None
        for role, name in release.IMAGES.items():
            repo = release.REGISTRY + name
            for tag, data in (("latest", b"old"), ("v0.0.1", b"new"), ("0.0.1", b"new")):
                manifest = data + role.encode()
                digest = "sha256:" + hashlib.sha256(manifest).hexdigest()
                self.refs[repo + ":" + tag] = self.refs[repo + "@" + digest] = manifest
            self.digests[role] = digest
        self.original = self.latest()
        stack = ExitStack()
        self.addCleanup(stack.close)
        stack.enter_context(patch.object(subprocess, "run", side_effect=self.command))
        self.git_tags = stack.enter_context(patch.object(subprocess, "check_output", return_value="v0.0.1\n"))
        self.messages = stack.enter_context(redirect_stdout(io.StringIO()))

    def latest(self):
        return {k: v for k, v in self.refs.items() if k.endswith(":latest")}

    def test_workflow_outputs_and_normal_promotion(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "outputs"
            with patch.dict(os.environ, GITHUB_REPOSITORY="zooway-dev/zooway", GITHUB_EVENT_NAME="push",
                            GITHUB_REF_NAME="v0.0.1", GITHUB_OUTPUT=str(output),
                            **{role.upper() + "_DIGEST": digest for role, digest in self.digests.items()}):
                release.main("tags")
                tags = output.read_text().splitlines()
                self.assertEqual("is_stable=true", tags[-1])
                for role, name in release.IMAGES.items():
                    i = tags.index(role + "_tags<<EOF")
                    self.assertEqual([release.REGISTRY + name + ":v0.0.1", release.REGISTRY + name + ":0.0.1",
                                      "EOF"], tags[i + 1:i + 4])
                release.main("promote")
        self.assertEqual(4, len(self.writes))
        self.assertEqual({k: self.refs[k.replace(":latest", ":v0.0.1")] for k in self.original}, self.latest())

    def test_registry_failure_is_not_a_missing_latest(self):
        error = subprocess.CompletedProcess([], 1, b"", b"token service: 404 Not Found")
        with patch.object(subprocess, "run", return_value=error), self.assertRaises(RuntimeError):
            release.inspect_digest("example:latest", allow_missing=True)

    def command(self, args, **kwargs):
        if args == ["git", "fetch", "--tags", "--force", "origin"]:
            return
        self.assertEqual(["docker", "buildx", "imagetools"], args[:3])
        if args[3:5] == ["inspect", "--raw"]:
            data = self.refs.get(args[5])
            return subprocess.CompletedProcess(args, 0 if data else 1, data, b"manifest unknown")
        self.assertEqual(["create", "--prefer-index=false", "-t"], args[3:6])
        dest, source = args[6:]
        self.assertTrue(source.startswith(dest.removesuffix(":latest") + "@sha256:"))
        self.refs[dest] = self.refs[source]
        self.writes.append(dest)
        if len(self.writes) == self.fail_on:
            # A request can succeed at GHCR but lose its acknowledgement.
            raise subprocess.CalledProcessError(1, args)

    def test_stale_release_and_preflight_failure_never_write(self):
        self.git_tags.return_value = "v0.0.2\n"
        release.promote("v0.0.1", self.digests)
        self.git_tags.return_value = "v0.0.1\n"
        self.refs[release.REGISTRY + "zooway-control:0.0.1"] = b"mismatch"
        with self.assertRaises(RuntimeError):
            release.promote("v0.0.1", self.digests)
        self.assertEqual([], self.writes)

    def test_third_write_failure_restores_existing_tags(self):
        self.fail_on = 3
        with self.assertRaises(subprocess.CalledProcessError):
            release.promote("v0.0.1", self.digests)
        self.assertEqual(self.original, self.latest())
        self.assertEqual(6, len(self.writes))

    def test_first_publish_failure_is_reported_and_resumable(self):
        for tag in self.original:
            del self.refs[tag]
        self.fail_on = 3
        with self.assertRaises(subprocess.CalledProcessError):
            release.promote("v0.0.1", self.digests)
        self.assertEqual(3, self.messages.getvalue().count("No previous"))
        release.promote("v0.0.1", self.digests)
        self.assertEqual(4, len(self.writes))
        self.assertEqual({k: self.refs[k.replace(":latest", ":v0.0.1")] for k in self.original}, self.latest())
