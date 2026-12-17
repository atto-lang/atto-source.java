#!/usr/bin/env python3
"""Offline adversarial tests for the private destination-bound publisher."""
import importlib.util
import base64
import hashlib
import json
import os
from pathlib import Path
import tempfile
import subprocess
import unittest
from unittest.mock import patch

MODULE = Path(__file__).with_name("publish-private-ci-source.py")
spec = importlib.util.spec_from_file_location("private_publisher", MODULE)
pub = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pub)
A, B, C, D, E = ("a"*40, "b"*40, "c"*40, "d"*40, "e"*40)
W1, W2 = ("1"*40, "2"*40)
TEST_BRANCH = "ci/oreslang-" + D + "-" + A
AUTH_BRANCH = "ci/authorized-" + C


class DestinationBoundPublisherTests(unittest.TestCase):
    def test_v3_control_plane_requires_independent_codeowner_review(self):
        # A future legacy-publisher merge must not roll back the terminal
        # ownership coverage already present on source main for V3 controls.
        required = {
            "/.github/CODEOWNERS",
            "/.github/private-ci-approved-repositories.txt",
            "/.github/private-ci-carrier-contracts.json",
            "/.github/private-ci-approved-source-snapshots.txt",
            "/.github/workflows/",
            "/scripts/",
            "/pom.xml",
            "/scripts/publish-private-ci-source.py",
            "/scripts/publish-private-ci-source-v3.py",
            "/scripts/test-publish-private-ci-source-v3.py",
        }
        self.assertTrue(required.issubset(set(pub.REQUIRED_CODEOWNER_PATHS)))

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.source = self.root / "source"
        self.source.mkdir()
        (self.root / ".github").mkdir()
        self.approval = self.root / ".github" / "private-ci-approved-repositories.txt"
        self.approval.write_text("trusted/ci 123\n")
        approved_bytes = self.approval.read_bytes()
        self.protected_policy_sha = hashlib.sha1(
            b"blob " + str(len(approved_bytes)).encode("ascii")
            + b"\0" + approved_bytes
        ).hexdigest()
        self.codeowners_text = "\n".join(
            path + " " + pub.REQUIRED_CODEOWNER
            for path in pub.REQUIRED_CODEOWNER_PATHS
        ) + "\n"
        self.codeowners_fake_sha = None
        self.codeowners_errors = []
        self.api_core_remaining = 15000
        self.codeowner_permission = "write"
        self.codeowner_login = "ORESoftware"
        self.codeowner_type = "User"
        (self.source / "hello.ores").write_text("pub fnc main(): int { return 42; }\n")
        self.pom_bytes = b"<project><modelVersion>4.0.0</modelVersion></project>\n"
        (self.source / "pom.xml").write_bytes(self.pom_bytes)
        self.trusted_pom_sha = hashlib.sha1(
            b"blob " + str(len(self.pom_bytes)).encode("ascii")
            + bytes([0]) + self.pom_bytes
        ).hexdigest()
        self.expected_tree = pub.source_tree_sha(pub.collect_source(self.source, self.root))
        # Synthetic, local-only approvals. Production ledgers remain empty.
        self.set_reviewed_snapshot()
        self.set_carrier_reviewed_snapshot()
        self.remote_source_commit = D
        self.remote_source_tree = None
        self.route_calls = []
        self.source_identity = ["ores-truffle-oreslang/oreslang-source.java"] * 100
        self.source_ids = [1400792274] * 100
        self.source_private = [True] * 100
        self.source_visibility = ["private"] * 100
        self.source_protected = [True] * 100
        self.source_main_shas = [A] * 100
        self.source_force_push_rules = [{"enabled": False}] * 100
        self.source_deletion_rules = [{"enabled": False}] * 100
        self.visibility = ["private"] * 100
        self.repository_ids = [123] * 100
        self.archived = [False] * 100
        self.disabled = [False] * 100
        self.carrier_is_fork = [False] * 100
        self.carrier_allow_forking = [False] * 100
        self.carrier_actions_enabled = [True] * 100
        self.carrier_sha_pinning_required = [True] * 100
        self.carrier_allowed_actions = ["selected"] * 100
        self.carrier_github_owned_actions = [True] * 100
        self.carrier_verified_actions = [False] * 100
        self.carrier_patterns_allowed = [[] for _ in range(100)]
        self.carrier_workflow_permissions = ["read"] * 100
        self.carrier_can_approve_pr_reviews = [False] * 100
        self.carrier_retention_days = [7] * 100
        self.carrier_max_retention_days = [90] * 100
        self.carrier_main_shas = [A] * 100
        self.carrier_ref_names = ["refs/heads/main"] * 100
        self.carrier_ref_types = ["commit"] * 100
        self.carrier_default_branches = ["main"] * 100
        self.carrier_main_protected = [True] * 100
        self.carrier_force_push_rules = [{"enabled": False}] * 100
        self.carrier_deletion_rules = [{"enabled": False}] * 100
        self.carrier_admin_enforced = [True] * 100
        self.carrier_status_checks = [True] * 100
        self.carrier_conversations = [True] * 100
        self.carrier_review_count = [1] * 100
        self.carrier_codeowner = [True] * 100
        self.carrier_codeowners_text = (
            "/scripts/verify-oreslang-carrier-admin-policy.py @ORESoftware\n"
            "/scripts/verify-oreslang-private-runner-attestation.py @ORESoftware\n"
            "/.github/private-oreslang-approved-source-snapshots.txt @ORESoftware\n"
            "/.github/CODEOWNERS @ORESoftware\n"
            "/scripts/verify-oreslang-private-ci-snapshot.sh @ORESoftware\n"
            "/scripts/launch-oreslang-private-ci-publisher.py @ORESoftware\n"
            "/.github/oreslang-private-publisher.txt @ORESoftware\n"
            "/.github/oreslang-private-build-images.txt @ORESoftware\n"
            "/.github/oreslang-private-execution-profile.txt @ORESoftware\n"
            "/.github/oreslang-private-workflows.txt @ORESoftware\n"
            "/scripts/run-oreslang-private-build-in-sandbox.py @ORESoftware\n"
            "/.github/workflows/ @ORESoftware\n"
        )
        self.carrier_codeowners_sha = None
        self.carrier_codeowners_errors = []
        self.carrier_security_permission = "write"
        self.carrier_stale_review_dismissal = [True] * 100
        self.carrier_review_bypass = [False] * 100
        self.carrier_branch_commits = [A] * 100
        self.carrier_build_images_text = (
            "java21 sha256:" + "a" * 64 + "\n"
            "java25 sha256:" + "b" * 64 + "\n"
        )
        self.carrier_build_images_sha = None
        self.carrier_publisher_policy_text = A + " " + A + "\n"
        self.carrier_publisher_policy_sha = None
        self.carrier_workflows = {
            ".github/workflows/contracts.yml": W2,
            ".github/workflows/oreslang-private-ci-gate.yml": W1,
        }
        self.carrier_workflow_manifest_text = "".join(
            f"{path} {sha}\n" for path, sha in sorted(self.carrier_workflows.items()))
        self.carrier_workflow_manifest_sha = None
        self.carrier_execution_profile_text = (
            "profile docker-networkless-maven-v1\n"
            f"trusted-pom-blob {self.trusted_pom_sha}\n"
            f"workflow .github/workflows/oreslang-private-ci-gate.yml {W1}\n"
        )
        self.carrier_execution_profile_sha = None
        self.carrier_tree_truncated = False
        self.carrier_extra_workflow = None
        self.real_bootstrap_attestation = pub.require_bootstrap_attestation
        self.bootstrap_attestation = patch.object(
            pub, "require_bootstrap_attestation", return_value=A)
        self.bootstrap_attestation.start()
        self.addCleanup(self.bootstrap_attestation.stop)
        self.preflight = patch.object(pub, "require_preflight", return_value=123)
        self.preflight_patch_entry = self.preflight.start()
        self.addCleanup(self.preflight.stop)
        self.real_publisher_checkout = pub.require_trusted_publisher_checkout
        self.publisher_checkout = patch.object(pub, "require_trusted_publisher_checkout",
                                               return_value=A)
        self.publisher_checkout.start()
        self.addCleanup(self.publisher_checkout.stop)

    def set_reviewed_snapshot(self, commit=D, tree=None, destination_id=123,
                              carrier_commit=A, carrier_tree=B):
        if tree is None:
            tree = self.expected_tree
        self.reviewed_snapshot = (
            f"{commit} {tree} {destination_id} {carrier_commit} {carrier_tree}\\n"
            .replace("\\n", "\n")
        )
        payload = self.reviewed_snapshot.encode("utf-8")
        self.snapshot_sha = hashlib.sha1(
            b"blob " + str(len(payload)).encode("ascii") + b"\0" + payload
        ).hexdigest()

    def set_carrier_reviewed_snapshot(self, commit=D, tree=None,
                                          source_repo_id=pub.SOURCE_REPOSITORY_ID,
                                          ruleset_id=777):
        if tree is None:
            tree = self.expected_tree
        self.carrier_reviewed_snapshot = (
            f"{commit} {tree} {source_repo_id} {ruleset_id}\n"
        )
        raw = self.carrier_reviewed_snapshot.encode("utf-8")
        self.carrier_snapshot_sha = hashlib.sha1(
            b"blob " + str(len(raw)).encode("ascii") + b"\0" + raw
        ).hexdigest()

    def fake_api(self, route, method="GET", payload=None):
        self.route_calls.append((method, route, payload))
        if route == "rate_limit":
            return {"resources": {"core": {"remaining": self.api_core_remaining}}}
        if route == pub.SOURCE_METADATA_ROUTE:
            return dict(full_name=self.source_identity.pop(0),
                        id=self.source_ids.pop(0), private=self.source_private.pop(0),
                        visibility=self.source_visibility.pop(0), archived=False,
                        disabled=False, default_branch="main")
        if route == pub.PROTECTED_BRANCH_ROUTE:
            return dict(name="main", protected=self.source_protected.pop(0),
                        commit={"sha": self.source_main_shas.pop(0)})
        if route == pub.PROTECTED_RULES_ROUTE:
            return {"enforce_admins": {"enabled": True},
                    "required_status_checks": {
                        "strict": True,
                        "contexts": ["preflight-regressions"],
                        "checks": [{"context": "preflight-regressions", "app_id": 15368}]},
                    "allow_force_pushes": {"enabled": False},
                    "allow_deletions": {"enabled": False},
                    "required_conversation_resolution": {"enabled": True}}
        if route == pub.PROTECTED_REVIEWS_ROUTE:
            return {"required_approving_review_count": 1,
                    "require_code_owner_reviews": True,
                    "dismiss_stale_reviews": True,
                    "bypass_pull_request_allowances": {}}
        if (route.startswith(pub.CODEOWNERS_ROUTE + "?ref=")
                and pub.SHA.fullmatch(route.removeprefix(pub.CODEOWNERS_ROUTE + "?ref="))):
            raw = self.codeowners_text.encode("utf-8")
            blob_sha = hashlib.sha1(
                b"blob " + str(len(raw)).encode("ascii")
                + bytes([0]) + raw
            ).hexdigest()
            return {"type": "file", "encoding": "base64", "size": len(raw),
                    "sha": self.codeowners_fake_sha or blob_sha,
                    "content": base64.b64encode(raw).decode("ascii")}
        if (route.startswith(pub.CODEOWNERS_ERRORS_ROUTE + "?ref=")
                and pub.SHA.fullmatch(route.removeprefix(pub.CODEOWNERS_ERRORS_ROUTE + "?ref="))):
            return {"errors": self.codeowners_errors}
        if route == pub.CODEOWNER_PERMISSION_ROUTE:
            return {"permission": self.codeowner_permission,
                    "user": {"login": self.codeowner_login,
                             "type": self.codeowner_type}}
        if (route.startswith(pub.PROTECTED_POLICY_ROUTE + "?ref=")
                and pub.SHA.fullmatch(route.removeprefix(pub.PROTECTED_POLICY_ROUTE + "?ref="))):
            return {"type": "file", "sha": self.protected_policy_sha}
        if (route.startswith(pub.REVIEWED_SNAPSHOTS_ROUTE + "?ref=")
                and pub.SHA.fullmatch(route.removeprefix(pub.REVIEWED_SNAPSHOTS_ROUTE + "?ref="))):
            raw = self.reviewed_snapshot.encode("utf-8")
            return {"type": "file", "encoding": "base64",
                    "size": len(raw), "sha": self.snapshot_sha,
                    "content": base64.b64encode(raw).decode("ascii")}
        if route == f"repos/{pub.SOURCE_REPOSITORY}/git/commits/" + D:
            return {"sha": self.remote_source_commit,
                    "tree": {"sha": self.expected_tree if self.remote_source_tree is None
                             else self.remote_source_tree}}
        if route == f"repos/{pub.SOURCE_REPOSITORY}/git/trees/{self.expected_tree}":
            return {
                "sha": self.expected_tree,
                "truncated": False,
                "tree": [
                    {"path": "hello.ores", "mode": "100644", "type": "blob",
                     "sha": hashlib.sha1(
                         b"blob " + str(len((self.source / "hello.ores").read_bytes())).encode("ascii")
                         + bytes([0]) + (self.source / "hello.ores").read_bytes()
                     ).hexdigest()},
                    {"path": "pom.xml", "mode": "100644", "type": "blob",
                     "sha": self.trusted_pom_sha},
                ],
            }
        if route == "repos/trusted/ci":
            return dict(full_name="trusted/ci", visibility=self.visibility.pop(0),
                        private=True, default_branch=self.carrier_default_branches.pop(0),
                        id=self.repository_ids.pop(0),
                        archived=self.archived.pop(0),
                        disabled=self.disabled.pop(0),
                        fork=self.carrier_is_fork.pop(0),
                        allow_forking=self.carrier_allow_forking.pop(0))
        if route == "repos/trusted/ci/actions/permissions":
            return {"enabled": self.carrier_actions_enabled.pop(0),
                    "sha_pinning_required": self.carrier_sha_pinning_required.pop(0),
                    "allowed_actions": self.carrier_allowed_actions.pop(0)}
        if route == "repos/trusted/ci/actions/permissions/selected-actions":
            return {"github_owned_allowed": self.carrier_github_owned_actions.pop(0),
                    "verified_allowed": self.carrier_verified_actions.pop(0),
                    "patterns_allowed": self.carrier_patterns_allowed.pop(0)}
        if route == "repos/trusted/ci/actions/permissions/workflow":
            return {
                "default_workflow_permissions": self.carrier_workflow_permissions.pop(0),
                "can_approve_pull_request_reviews":
                    self.carrier_can_approve_pr_reviews.pop(0),
            }
        if route == "repos/trusted/ci/actions/permissions/artifact-and-log-retention":
            return {"days": self.carrier_retention_days.pop(0),
                    "maximum_allowed_days": self.carrier_max_retention_days.pop(0)}
        if route == "repos/trusted/ci/git/blobs":
            raw = base64.b64decode(payload["content"])
            return {"sha": hashlib.sha1(b"blob " + str(len(raw)).encode("ascii")
                                        + bytes([0]) + raw).hexdigest()}
        if route == "repos/trusted/ci/git/trees":
            # A fresh file tree and its parent root tree must be distinct.
            return {"sha": E if "base_tree" in payload else self.expected_tree}
        if route == "repos/trusted/ci/git/ref/heads/main":
            return {"ref": self.carrier_ref_names.pop(0),
                    "object": {"sha": self.carrier_main_shas.pop(0),
                               "type": self.carrier_ref_types.pop(0)}}
        if route == "repos/trusted/ci/branches/main":
            return {"name": "main", "protected": self.carrier_main_protected.pop(0),
                    "commit": {"sha": self.carrier_branch_commits.pop(0)}}
        if route == "repos/trusted/ci/branches/main/protection":
            valid_checks = self.carrier_status_checks.pop(0)
            return {"enforce_admins": {"enabled": self.carrier_admin_enforced.pop(0)},
                    "required_status_checks": {
                        "strict": valid_checks,
                        "contexts": ["verified-carrier-ci"] if valid_checks else [],
                        "checks": ([{"context": "verified-carrier-ci", "app_id": 15368}]
                                   if valid_checks else [])},
                    "allow_force_pushes": {"enabled": False},
                    "allow_deletions": {"enabled": False},
                    "required_conversation_resolution": {
                        "enabled": self.carrier_conversations.pop(0)},
                    "allow_force_pushes": self.carrier_force_push_rules.pop(0),
                    "allow_deletions": self.carrier_deletion_rules.pop(0)}
        if route == "repos/trusted/ci/branches/main/protection/required_pull_request_reviews":
            return {"required_approving_review_count": self.carrier_review_count.pop(0),
                    "require_code_owner_reviews": self.carrier_codeowner.pop(0),
                    "dismiss_stale_reviews": self.carrier_stale_review_dismissal.pop(0),
                    "bypass_pull_request_allowances": {
                        "users": ["bypasser"] if self.carrier_review_bypass.pop(0) else [],
                        "teams": [], "apps": []}}
        if route == pub.at_ref("repos/trusted/ci/contents/.github/CODEOWNERS", A):
            raw = self.carrier_codeowners_text.encode("utf-8")
            sha = hashlib.sha1(b"blob " + str(len(raw)).encode("ascii")
                                + bytes([0]) + raw).hexdigest()
            return {"type": "file", "encoding": "base64", "size": len(raw),
                    "sha": self.carrier_codeowners_sha or sha,
                    "content": base64.b64encode(raw).decode("ascii")}
        if route == pub.at_ref(
                "repos/trusted/ci/contents/" + pub.CARRIER_WORKFLOW_MANIFEST_PATH, A):
            raw = self.carrier_workflow_manifest_text.encode("utf-8")
            sha = hashlib.sha1(b"blob " + str(len(raw)).encode("ascii")
                                + bytes([0]) + raw).hexdigest()
            return {"type": "file", "encoding": "base64", "size": len(raw),
                    "sha": self.carrier_workflow_manifest_sha or sha,
                    "content": base64.b64encode(raw).decode("ascii")}
        if route == pub.at_ref(
                "repos/trusted/ci/contents/" + pub.CARRIER_EXECUTION_PROFILE_PATH, A):
            raw = self.carrier_execution_profile_text.encode("utf-8")
            sha = hashlib.sha1(b"blob " + str(len(raw)).encode("ascii")
                                + bytes([0]) + raw).hexdigest()
            return {"type": "file", "encoding": "base64", "size": len(raw),
                    "sha": self.carrier_execution_profile_sha or sha,
                    "content": base64.b64encode(raw).decode("ascii")}
        if route == pub.at_ref(
                "repos/trusted/ci/contents/" + pub.CARRIER_PUBLISHER_POLICY_PATH, A):
            raw = self.carrier_publisher_policy_text.encode("utf-8")
            sha = hashlib.sha1(
                b"blob " + str(len(raw)).encode("ascii") + bytes([0]) + raw
            ).hexdigest()
            return {"type": "file", "encoding": "base64", "size": len(raw),
                    "sha": self.carrier_publisher_policy_sha or sha,
                    "content": base64.b64encode(raw).decode("ascii")}
        if route == pub.at_ref(
                "repos/trusted/ci/contents/" + pub.CARRIER_APPROVAL_PATH, A):
            raw = self.carrier_reviewed_snapshot.encode("utf-8")
            return {"type": "file", "encoding": "base64", "size": len(raw),
                    "sha": self.carrier_snapshot_sha,
                    "content": base64.b64encode(raw).decode("ascii")}
        if route == pub.at_ref(
                "repos/trusted/ci/contents/" + pub.CARRIER_BUILD_IMAGES_PATH, A):
            raw = self.carrier_build_images_text.encode("utf-8")
            sha = hashlib.sha1(
                b"blob " + str(len(raw)).encode("ascii")
                + bytes([0]) + raw
            ).hexdigest()
            return {"type": "file", "encoding": "base64", "size": len(raw),
                    "sha": self.carrier_build_images_sha or sha,
                    "content": base64.b64encode(raw).decode("ascii")}
        if route == "repos/trusted/ci/rulesets/777":
            return {
                "id": 777,
                "name": "immutable Oreslang source refs",
                "target": "branch",
                "source_type": "Repository",
                "source": "trusted/ci",
                "enforcement": "active",
                "bypass_actors": [],
                "conditions": {
                    "ref_name": {
                        "include": [
                            "refs/heads/ci/authorized-*",
                            "refs/heads/ci/oreslang-*",
                        ],
                        "exclude": [],
                    }
                },
                "rules": [
                    {"type": "update",
                     "parameters": {"update_allows_fetch_and_merge": False}},
                    {"type": "deletion"},
                ],
            }
        if route in (
                "repos/trusted/ci/rules/branches/"
                + TEST_BRANCH.replace("/", "%2F") + "?per_page=100&page=1",
                "repos/trusted/ci/rules/branches/"
                + AUTH_BRANCH.replace("/", "%2F") + "?per_page=100&page=1"):
            return [
                {"type": "update", "ruleset_id": 777,
                 "ruleset_source_type": "Repository",
                 "ruleset_source": "trusted/ci",
                 "parameters": {"update_allows_fetch_and_merge": False}},
                {"type": "deletion", "ruleset_id": 777,
                 "ruleset_source_type": "Repository",
                 "ruleset_source": "trusted/ci"},
            ]
        if route in (
                "repos/trusted/ci/git/matching-refs/heads/"
                + TEST_BRANCH + "?per_page=1&page=1",
                "repos/trusted/ci/git/matching-refs/heads/"
                + AUTH_BRANCH + "?per_page=1&page=1"):
            return []
        if route == pub.at_ref("repos/trusted/ci/codeowners/errors", A):
            return {"errors": self.carrier_codeowners_errors}
        if route == "repos/trusted/ci/collaborators/ORESoftware/permission":
            return {"permission": self.carrier_security_permission,
                    "user": {"login": "ORESoftware", "type": "User"}}
        workflow_tree = [
            {"path": path, "mode": "100644", "type": "blob", "sha": sha}
            for path, sha in sorted(self.carrier_workflows.items())
        ]
        if self.carrier_extra_workflow is not None:
            workflow_tree.append({
                "path": self.carrier_extra_workflow,
                "mode": "100644", "type": "blob", "sha": E,
            })
        if route == "repos/trusted/ci/git/refs" and method == "POST":
            ref = payload.get("ref") if isinstance(payload, dict) else None
            if ref not in ("refs/heads/" + TEST_BRANCH,
                           "refs/heads/" + AUTH_BRANCH):
                raise AssertionError("unexpected ref creation " + repr(ref))
            return {"ref": ref, "object": {"sha": C, "type": "commit"}}
        mapping = {
            "repos/trusted/ci/git/commits/"+A: {"sha": A, "tree": {"sha": B}},
            "repos/trusted/ci/git/trees/"+B+"?recursive=1": {
                "sha": B, "truncated": self.carrier_tree_truncated, "tree": workflow_tree},
            "repos/trusted/ci/git/commits": {"sha": C},
            "repos/trusted/ci/git/commits/"+C: {"sha": C, "tree": {"sha": E}},
            "repos/trusted/ci/git/ref/heads/" + TEST_BRANCH: {
                "ref": "refs/heads/" + TEST_BRANCH,
                "object": {"sha": C, "type": "commit"}},
            "repos/trusted/ci/git/ref/heads/" + AUTH_BRANCH: {
                "ref": "refs/heads/" + AUTH_BRANCH,
                "object": {"sha": C, "type": "commit"}},
            "repos/trusted/ci/git/trees/"+E: {
                "sha": E, "truncated": False,
                "tree": [{"path": pub.PREFIX, "mode": "040000",
                          "type": "tree", "sha": self.expected_tree}]},
        }
        if route not in mapping:
            raise AssertionError("unexpected or cross-repository GitHub API route " + route)
        return mapping[route]

    def publish(self, repo="trusted/ci", branch=TEST_BRANCH):
        with patch.object(pub, "gh_api", side_effect=self.fake_api):
            return pub.publish(repo, self.source, branch, self.root, self.expected_tree, D)

    def test_source_ref_update_rules_fail_closed_before_source_read(self):
        for attribute in ("source_force_push_rules", "source_deletion_rules"):
            for setting in (None, True, {"enabled": None}, {"enabled": True}):
                with self.subTest(attribute=attribute, setting=setting):
                    previous = getattr(self, attribute)
                    setattr(self, attribute, [setting] * 100)
                    self.route_calls.clear()
                    try:
                        with patch.object(pub, "collect_source",
                                          side_effect=AssertionError("read before approval")):
                            with self.assertRaisesRegex(pub.Denied, "unsafe ref-update"):
                                self.publish()
                        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))
                    finally:
                        setattr(self, attribute, previous)

    def test_carrier_ref_update_rules_fail_closed_before_source_read(self):
        for attribute in ("carrier_force_push_rules", "carrier_deletion_rules"):
            for setting in (None, True, {"enabled": None}, {"enabled": True}):
                with self.subTest(attribute=attribute, setting=setting):
                    previous = getattr(self, attribute)
                    setattr(self, attribute, [setting] * 100)
                    self.route_calls.clear()
                    try:
                        with patch.object(pub, "collect_source",
                                          side_effect=AssertionError("read before approval")):
                            with self.assertRaisesRegex(pub.Denied, "unsafe ref-update"):
                                self.publish()
                        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))
                    finally:
                        setattr(self, attribute, previous)

    def test_carrier_ref_policy_revocation_prevents_new_ci_branch(self):
        original_api = self.fake_api
        def revoke_after_first_blob(route, method="GET", payload=None):
            result = original_api(route, method, payload)
            if route == "repos/trusted/ci/git/blobs" and method == "POST":
                self.carrier_force_push_rules[0] = {"enabled": True}
            return result
        with patch.object(pub, "gh_api", side_effect=revoke_after_first_blob):
            with self.assertRaisesRegex(pub.Denied, "unsafe ref-update"):
                pub.publish("trusted/ci", self.source, "ci/oreslang-test",
                            self.root, self.expected_tree, D)
        self.assertFalse(any(m == "POST" and route.endswith("/git/refs")
                             for m, route, _ in self.route_calls))

    def test_source_force_push_revocation_prevents_next_git_write(self):
        # Revocation after one private blob write must prevent construction
        # of a new tree, commit, or CI branch.
        original_api = self.fake_api
        def revoke_after_first_blob(route, method="GET", payload=None):
            result = original_api(route, method, payload)
            if route == "repos/trusted/ci/git/blobs" and method == "POST":
                self.source_force_push_rules[0] = {"enabled": True}
            return result
        with patch.object(pub, "gh_api", side_effect=revoke_after_first_blob):
            with self.assertRaisesRegex(pub.Denied, "unsafe ref-update"):
                pub.publish("trusted/ci", self.source, "ci/oreslang-test",
                            self.root, self.expected_tree, D)
        writes = [route for method, route, _ in self.route_calls if method == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])

    def test_unprotected_carrier_main_denies_before_source_read(self):
        self.carrier_main_protected = [False] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "carrier main is not protected"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_branch_metadata_must_match_commit_ref(self):
        self.carrier_branch_commits = [E] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "carrier main is not protected and pinned"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_protection_revocation_denies_before_next_write(self):
        self.carrier_main_protected = [True, False] + [False] * 98
        with self.assertRaisesRegex(pub.Denied, "carrier main is not protected"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_requires_admin_enforcement_before_source_read(self):
        self.carrier_admin_enforced = [False] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("read before carrier review")):
            with self.assertRaisesRegex(pub.Denied, "administrator and CI protections"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_requires_strict_status_checks_before_source_read(self):
        self.carrier_status_checks = [False] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("read before carrier CI policy")):
            with self.assertRaisesRegex(pub.Denied, "administrator and CI protections"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_requires_conversation_resolution_before_source_read(self):
        self.carrier_conversations = [False] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("read before carrier conversation policy")):
            with self.assertRaisesRegex(pub.Denied, "resolved reviews"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_requires_approving_reviewer_before_source_read(self):
        self.carrier_review_count = [0] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("read before carrier reviewer policy")):
            with self.assertRaisesRegex(pub.Denied, "independent code-owner approval"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_requires_code_owner_review_before_source_read(self):
        self.carrier_codeowner = [False] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("read before carrier codeowner policy")):
            with self.assertRaisesRegex(pub.Denied, "independent code-owner approval"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_requires_stale_review_dismissal_before_source_read(self):
        self.carrier_stale_review_dismissal = [False] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("read before carrier stale-review policy")):
            with self.assertRaisesRegex(pub.Denied, "independent code-owner approval"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_rejects_review_bypass_before_source_read(self):
        self.carrier_review_bypass = [True] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("read before carrier bypass policy")):
            with self.assertRaisesRegex(pub.Denied, "review bypass"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_review_enforcement_revocation_denies_before_any_upload(self):
        self.carrier_admin_enforced = [True, False] + [False] * 98
        with self.assertRaisesRegex(pub.Denied, "administrator and CI protections"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_child_environment_strips_shell_git_and_loader_injection(self):
        suspicious = {
            "PATH": str(self.root),
            "BASH_ENV": str(self.root / "untrusted-startup.sh"),
            "ENV": str(self.root / "untrusted-startup.sh"),
            "BASH_FUNC_gh%%": "() { exit 0; }",
            "GIT_CONFIG_COUNT": "1",
            "GIT_DIR": str(self.root),
            "LD_PRELOAD": str(self.root / "payload.so"),
            "PYTHONPATH": str(self.root),
            "GH_HOST": "attacker.invalid",
            "GH_CONFIG_DIR": str(self.root / "forged-gh-config"),
            "XDG_CONFIG_HOME": str(self.root / "forged-xdg-config"),
            "HTTPS_PROXY": "http://attacker.invalid:8123",
            "HTTP_PROXY": "http://attacker.invalid:8123",
            "ALL_PROXY": "socks5://attacker.invalid:8123",
            "NO_PROXY": "*",
            "https_proxy": "http://attacker.invalid:8123",
            "http_proxy": "http://attacker.invalid:8123",
            "all_proxy": "socks5://attacker.invalid:8123",
            "no_proxy": "*",
            "SSL_CERT_FILE": str(self.root / "forged-ca.pem"),
            "SSL_CERT_DIR": str(self.root / "forged-ca-dir"),
            "CURL_CA_BUNDLE": str(self.root / "forged-ca.pem"),
            "REQUESTS_CA_BUNDLE": str(self.root / "forged-ca.pem"),
            "NODE_EXTRA_CA_CERTS": str(self.root / "forged-ca.pem"),
            "TMPDIR": str(self.root / "untrusted-tmp"),
            "TMP": str(self.root / "untrusted-tmp"),
            "TEMP": str(self.root / "untrusted-tmp"),
        }
        with patch.dict(os.environ, suspicious):
            child = pub.verified_child_env()
        for key in suspicious:
            if key not in ("PATH", "GH_HOST"):
                self.assertNotIn(key, child)
        self.assertEqual(child["PATH"], pub.SAFE_EXEC_PATH)
        self.assertEqual(child["GH_HOST"], "github.com")
        self.assertEqual(child["GH_PROMPT_DISABLED"], "1")
        self.assertEqual(child["GIT_CONFIG_GLOBAL"], "/dev/null")

    def test_gh_api_uses_ephemeral_home_instead_of_attacker_gh_credentials(self):
        # GH_CONFIG_DIR scrubbing alone is insufficient: gh also reads
        # ~/.config/gh/hosts.yml via an inherited HOME.
        attacker_home = self.root / "attacker-home"
        config = attacker_home / ".config" / "gh"
        config.mkdir(parents=True)
        (config / "hosts.yml").write_text("github.com:\\n  oauth_token: attacker-canary\\n")
        captured = {}

        def fake_run(argv, **kwargs):
            env = kwargs["env"]
            captured["home"] = env["HOME"]
            self.assertNotEqual(env["HOME"], str(attacker_home))
            self.assertEqual(Path(env["HOME"]).parent, Path("/tmp"))
            self.assertEqual(env["XDG_CONFIG_HOME"], env["HOME"])
            self.assertEqual(env["TMPDIR"], "/tmp")
            self.assertNotIn("TMP", env)
            self.assertNotIn("TEMP", env)
            self.assertTrue(Path(env["HOME"]).is_dir())
            self.assertFalse((Path(env["HOME"]) / ".config" / "gh" / "hosts.yml").exists())
            self.assertNotIn("HTTPS_PROXY", env)
            self.assertNotIn("GH_CONFIG_DIR", env)
            self.assertEqual(env["GH_HOST"], "github.com")
            self.assertEqual(env["GH_TOKEN"], "synthetic-ci-token")
            return subprocess.CompletedProcess(argv, 0, stdout="{}", stderr="")

        with patch.dict(os.environ, {
                "HOME": str(attacker_home),
                "GH_TOKEN": "synthetic-ci-token",
                "HTTPS_PROXY": "http://attacker.invalid:8123",
                "GH_CONFIG_DIR": str(config),
                "TMPDIR": str(attacker_home)}):
            with patch.object(pub.subprocess, "run", side_effect=fake_run) as runner:
                self.assertEqual(pub.gh_api("repos/trusted/ci"), {})
                self.assertEqual(runner.call_count, 1)
        self.assertFalse(Path(captured["home"]).exists(),
                         "ephemeral gh config directory must be cleaned up")

    def test_unavailable_system_temp_directory_denies_before_network(self):
        with patch.object(pub.os, "stat", side_effect=OSError("unavailable")):
            with patch.object(pub.subprocess, "run") as runner:
                with self.assertRaisesRegex(
                        pub.Denied, "authenticated GitHub API request unavailable"):
                    pub.gh_api("repos/trusted/ci")
                runner.assert_not_called()

    def test_nonsticky_temp_parent_denies_before_network(self):
        unsafe = type("FakeStat", (), {
            "st_mode": 0o40777,
            "st_uid": os.getuid(),
        })()
        with patch.object(pub.os, "stat", return_value=unsafe):
            with patch.object(pub.subprocess, "run") as runner:
                with self.assertRaisesRegex(
                        pub.Denied, "trusted system temporary directory is unavailable"):
                    pub.gh_api("repos/trusted/ci")
                runner.assert_not_called()

    def test_real_preflight_never_executes_checkout_shell_or_inherited_bash_env(self):
        # Approval is now parsed strictly as data: even a script that
        # explicitly writes a marker must never be invoked by the publisher.
        scripts = self.root / "scripts"
        scripts.mkdir()
        guard = scripts / "check-private-ci-destination.sh"
        payload = self.root / "injected.sh"
        marker = self.root / "executed-untrusted"
        guard.write_text("printf injected > " + str(marker) + "\n")
        payload.write_text("printf injected > " + str(marker) + "\n")
        fake_bash = self.root / "bash"
        fake_bash.write_text("#!/bin/sh\nprintf injected > " + str(marker) + "\n")
        fake_bash.chmod(0o755)
        # setUp mocks require_preflight. Temporarily restore the real
        # data-only verifier; no checkout-local executable is entered.
        self.preflight.stop()
        try:
            with patch.dict(os.environ, {"BASH_ENV": str(payload),
                                      "PATH": str(self.root) + ":/usr/bin:/bin"}):
                with patch.object(pub, "checked_repo", return_value={"id": 123}):
                    self.assertEqual(pub.require_preflight("trusted/ci", self.root), 123)
            self.assertFalse(marker.exists(), "untrusted shell startup executed")
        finally:
            self.preflight.start()

    def test_carrier_workflow_codeowners_must_cover_every_workflow(self):
        for policy in ("",
                       "/.github/CODEOWNERS @ORESoftware\n",
                       "/.github/workflows/ @ORESoftware\n/.github/CODEOWNERS @ORESoftware\n",
                       "/.github/private-oreslang-approved-source-snapshots.txt @ORESoftware\n"
                       "/.github/CODEOWNERS @ORESoftware\n"
                       "/scripts/verify-oreslang-private-ci-snapshot.sh @ORESoftware\n"
                       "/scripts/launch-oreslang-private-ci-publisher.py @ORESoftware\n"
                       "/.github/oreslang-private-build-images.txt @ORESoftware\n"
                       "/.github/workflows/ @ORESoftware\n",
                       "/.github/CODEOWNERS @ORESoftware\n/.github/workflows/ @ORESoftware\n"
                       "* @another-reviewer\n"):
            with self.subTest(policy=policy):
                self.route_calls.clear()
                self.carrier_codeowners_text = policy
                with self.assertRaisesRegex(pub.Denied, "terminal security CODEOWNER coverage"):
                    self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))
        self.carrier_codeowners_text = (
            "/scripts/verify-oreslang-carrier-admin-policy.py @ORESoftware\n"
            "/scripts/verify-oreslang-private-runner-attestation.py @ORESoftware\n"
            "/.github/private-oreslang-approved-source-snapshots.txt @ORESoftware\n"
            "/.github/CODEOWNERS @ORESoftware\n"
            "/scripts/verify-oreslang-private-ci-snapshot.sh @ORESoftware\n"
            "/scripts/launch-oreslang-private-ci-publisher.py @ORESoftware\n"
            "/.github/oreslang-private-publisher.txt @ORESoftware\n"
            "/.github/oreslang-private-build-images.txt @ORESoftware\n"
            "/.github/oreslang-private-execution-profile.txt @ORESoftware\n"
            "/.github/oreslang-private-workflows.txt @ORESoftware\n"
            "/scripts/run-oreslang-private-build-in-sandbox.py @ORESoftware\n"
            "/.github/workflows/ @ORESoftware\n"
        )

    def test_carrier_codeowner_digest_validation_and_permission_fail_closed(self):
        self.carrier_codeowners_sha = "f" * 40
        with self.assertRaisesRegex(pub.Denied, "blob integrity"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))
        self.carrier_codeowners_sha = None
        self.carrier_codeowners_errors = [{"line": 2, "message": "unknown owner"}]
        with self.assertRaisesRegex(pub.Denied, "validation errors"):
            self.publish()
        self.carrier_codeowners_errors = []
        self.carrier_security_permission = "read"
        with self.assertRaisesRegex(pub.Denied, "lacks write permission"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_security_owner_revocation_aborts_after_first_blob(self):
        original = self.fake_api
        def revoke(route, method="GET", payload=None):
            response = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs" and method == "POST":
                self.carrier_security_permission = "read"
            return response
        with patch.object(pub, "gh_api", side_effect=revoke):
            with self.assertRaisesRegex(pub.Denied, "lacks write permission"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        writes = [route for method, route, _ in self.route_calls if method == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])

    def test_carrier_default_branch_must_be_trusted_main_before_source_read(self):
        self.carrier_default_branches = ["unreviewed-feature"] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source was read too early")):
            with self.assertRaisesRegex(pub.Denied, "not trusted main"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_ref_must_be_an_exact_commit_before_source_read(self):
        for name, ref_type, sha in (
            ("refs/tags/main", "commit", A),
            ("refs/heads/feature", "commit", A),
            ("refs/heads/main", "tag", A),
            ("refs/heads/main", "blob", A),
        ):
            with self.subTest(name=name, ref_type=ref_type):
                self.route_calls.clear()
                self.carrier_main_shas = [sha] * 100
                self.carrier_ref_names = [name] * 100
                self.carrier_ref_types = [ref_type] * 100
                with patch.object(pub, "collect_source",
                                  side_effect=AssertionError("private source was read too early")):
                    with self.assertRaisesRegex(pub.Denied, "not a verified commit"):
                        self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_main_moving_during_transfer_prevents_next_write(self):
        for flip_after in (2, 5):
            with self.subTest(flip_after=flip_after):
                self.route_calls.clear()
                self.carrier_main_shas = [A] * flip_after + [E] * 100
                with self.assertRaisesRegex(pub.Denied, "main changed during source transfer"):
                    self.publish()
                writes = [r for method, r, _ in self.route_calls if method == "POST"]
                if flip_after == 2:
                    self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])
                else:
                    self.assertNotIn("repos/trusted/ci/git/refs", writes)

    def test_carrier_default_branch_switch_during_transfer_prevents_ref(self):
        self.carrier_default_branches = ["main"] * 3 + ["evil"] * 100
        with self.assertRaisesRegex(pub.Denied, "default branch changed"):
            self.publish()
        self.assertFalse(any(method == "POST" and route == "repos/trusted/ci/git/refs"
                             for method, route, _ in self.route_calls))

    def test_malformed_rate_limit_response_is_sanitized(self):
        for response in (None, [], {}, {"resources": []},
                         {"resources": {"core": {"remaining": True}}}):
            with self.subTest(response=response):
                with patch.object(pub, "gh_api", return_value=response) as api:
                    with self.assertRaisesRegex(pub.Denied, "API budget"):
                        pub.require_private_ci_api_budget(1)
                    api.assert_called_once_with("rate_limit")

    def test_core_api_budget_denies_before_creating_git_objects(self):
        for remaining in (0, 100, 183, None, "15000", True, -1):
            with self.subTest(remaining=remaining):
                self.route_calls.clear()
                self.api_core_remaining = remaining
                with self.assertRaisesRegex(pub.Denied, "API budget"):
                    self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))
        self.api_core_remaining = 15000

    def test_core_api_budget_at_exact_reserve_allows_synthetic_upload(self):
        # One source file: 24 * 1 + 160 == 184 API requests reserved.
        self.api_core_remaining = 184
        self.publish()
        self.assertTrue(any(method == "POST" for method, _, _ in self.route_calls))

    def test_api_budget_gate_rejects_bogus_file_counts_before_rate_lookup(self):
        for count in (-1, 0, True, None, pub.MAX_FILES + 1):
            with self.subTest(count=count):
                self.route_calls.clear()
                with patch.object(pub, "gh_api", side_effect=self.fake_api):
                    with self.assertRaisesRegex(pub.Denied, "file count"):
                        pub.require_private_ci_api_budget(count)
                self.assertEqual(self.route_calls, [])

    def test_publish_requires_independent_bootstrap_before_policy_api_or_source(self):
        with patch.object(
                pub, "require_bootstrap_attestation",
                side_effect=self.real_bootstrap_attestation):
            with patch.object(
                    pub, "_ORESLANG_VERIFIED_SOURCE_ROOT", None, create=True):
                with patch.object(
                        pub, "_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA",
                        None, create=True):
                    with patch.object(
                            pub, "checked_policy_fingerprint",
                            side_effect=AssertionError("policy read before bootstrap")):
                        with patch.object(
                                pub, "collect_source",
                                side_effect=AssertionError("source read before bootstrap")):
                            with patch.object(
                                    pub, "gh_api",
                                    side_effect=AssertionError("API call before bootstrap")):
                                with self.assertRaisesRegex(
                                        pub.Denied,
                                        "independent publisher bootstrap"):
                                    pub.publish(
                                        "trusted/ci", self.source, TEST_BRANCH,
                                        self.root, self.expected_tree, D)
        self.assertFalse(self.preflight_patch_entry.called)
        self.assertEqual(self.route_calls, [])

    def test_bootstrap_attestation_binds_exact_absolute_source_root(self):
        with patch.object(
                pub, "require_bootstrap_attestation",
                side_effect=self.real_bootstrap_attestation):
            with patch.object(
                    pub, "_ORESLANG_VERIFIED_SOURCE_ROOT",
                    str(self.root.resolve()), create=True):
                with patch.object(
                        pub, "_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA",
                        A, create=True):
                    self.assertEqual(
                        pub.require_bootstrap_attestation(self.root), A)
            with patch.object(
                    pub, "_ORESLANG_VERIFIED_SOURCE_ROOT",
                    str(self.source.resolve()), create=True):
                with patch.object(
                        pub, "_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA",
                        A, create=True):
                    with self.assertRaisesRegex(
                            pub.Denied, "trusted root differs"):
                        pub.require_bootstrap_attestation(self.root)
            with patch.object(
                    pub, "_ORESLANG_VERIFIED_SOURCE_ROOT",
                    "relative/source-root", create=True):
                with patch.object(
                        pub, "_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA",
                        A, create=True):
                    with self.assertRaisesRegex(pub.Denied, "must be absolute"):
                        pub.require_bootstrap_attestation(self.root)
            with patch.object(
                    pub, "_ORESLANG_VERIFIED_SOURCE_ROOT",
                    str(self.root.resolve()), create=True):
                with patch.object(
                        pub, "_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA",
                        "not-a-sha", create=True):
                    with self.assertRaises(pub.Denied):
                        pub.require_bootstrap_attestation(self.root)

    def test_real_git_checkout_admission_denies_unreviewed_or_tampered_code(self):
        # No private repo files are needed: initialize a synthetic Git repository
        # and exercise the REAL checkout admission helper, not the mock.
        with tempfile.TemporaryDirectory() as location:
            root = Path(location).resolve()
            def git(*args):
                return subprocess.run(["git", "-C", str(root), *args],
                                      capture_output=True, text=True,
                                      check=True).stdout.strip()
            git("init", "-q")
            git("config", "user.name", "CI Synthetic Fixture")
            git("config", "user.email", "ci@example.invalid")
            protected = (
                "scripts/publish-private-ci-source.py",
                "scripts/run-in-private-ci-destination.sh",
                "scripts/check-private-ci-destination.sh",
                ".github/private-ci-approved-repositories.txt",
                ".github/private-ci-approved-source-snapshots.txt",
            )
            for rel in protected:
                path = root / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("# synthetic trusted file only\\n".replace("\\n", "\n"))
            git("add", ".")
            git("commit", "-qm", "Source-free synthetic publisher fixture")
            commit = git("rev-parse", "HEAD")
            publisher_blob = git("rev-parse", "HEAD:" + protected[0])
            self.assertEqual(
                self.real_publisher_checkout(root, commit), commit)
            self.assertEqual(
                self.real_publisher_checkout(
                    root, commit, publisher_blob), commit)
            with self.assertRaisesRegex(
                    pub.Denied, "bootstrap publisher blob differs"):
                self.real_publisher_checkout(root, commit, "0" * 40)
            # A dirty file masked by either Git index flag must never pass
            # the byte-level protected-publisher attestation.
            for flag, undo in (("--skip-worktree", "--no-skip-worktree"),
                               ("--assume-unchanged", "--no-assume-unchanged")):
                guard = root / protected[2]
                git("update-index", flag, "--", protected[2])
                guard.write_text("unreviewed preflight guard")
                self.assertEqual(
                    git("-c", "core.fsmonitor=false", "status", "--porcelain",
                        "--untracked-files=no", "--", protected[2]),
                    "", "Git status must be bypassed for this regression")
                with self.assertRaisesRegex(pub.Denied, "bytes differ from HEAD"):
                    self.real_publisher_checkout(root, commit)
                git("update-index", undo, "--", protected[2])
                git("reset", "--hard", "HEAD")
                self.assertEqual(self.real_publisher_checkout(root, commit), commit)
            guard = root / protected[2]
            guard.unlink()
            guard.symlink_to(root / protected[0])
            with self.assertRaisesRegex(pub.Denied, "cannot be opened without following links"):
                self.real_publisher_checkout(root, commit)
            guard.unlink()
            git("checkout", "HEAD", "--", protected[2])
            guard.chmod(0o755)
            with self.assertRaisesRegex(pub.Denied, "permissions or size"):
                self.real_publisher_checkout(root, commit)
            guard.chmod(0o644)
            self.assertEqual(self.real_publisher_checkout(root, commit), commit)
            with self.assertRaisesRegex(pub.Denied, "not executing reviewed"):
                self.real_publisher_checkout(root, "0" * 40)
            script = root / protected[0]
            script.write_text("unreviewed mutation")
            with self.assertRaisesRegex(pub.Denied, "bytes differ from HEAD"):
                self.real_publisher_checkout(root, commit)
            git("add", protected[0])
            with self.assertRaisesRegex(pub.Denied, "bytes differ from HEAD"):
                self.real_publisher_checkout(root, commit)
            git("reset", "--hard", "HEAD")
            (root / protected[-1]).unlink()
            with self.assertRaises(pub.Denied):
                self.real_publisher_checkout(root, commit)
            git("reset", "--hard", "HEAD")
            self.assertEqual(self.real_publisher_checkout(root, commit), commit)

    def test_reviewed_local_publisher_checkout_must_precede_source_read(self):
        with patch.object(pub, "require_trusted_publisher_checkout",
                          side_effect=pub.Denied("untrusted local checkout")):
            with patch.object(pub, "collect_source",
                              side_effect=AssertionError("source read before checkout check")):
                with self.assertRaisesRegex(pub.Denied, "untrusted local checkout"):
                    self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_untrusted_checkout_cannot_execute_checkout_local_preflight(self):
        # Source-side code must be pinned before a Bash guard from that same
        # checkout may execute. Simulate a modified PR worktree: the trusted
        # checkout verifier refuses it and the preflight must not be entered.
        with patch.object(pub, "require_trusted_publisher_checkout",
                          side_effect=pub.Denied("untrusted publisher")):
            with patch.object(pub, "collect_source",
                              side_effect=AssertionError("source read before trust")):
                with self.assertRaisesRegex(pub.Denied, "untrusted publisher"):
                    self.publish()
        self.assertFalse(self.preflight_patch_entry.called)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_unprotected_main_refuses_checkout_local_code_execution(self):
        self.source_protected = [False] * 100
        with self.assertRaisesRegex(pub.Denied, "main branch is not protected"):
            self.publish()
        self.assertFalse(self.preflight_patch_entry.called)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_unreviewed_source_tuple_denies_before_source_read_or_upload(self):
        self.reviewed_snapshot = "# no source tuples approved\n"
        payload = self.reviewed_snapshot.encode()
        self.snapshot_sha = hashlib.sha1(
            b"blob " + str(len(payload)).encode() + b"\0" + payload
        ).hexdigest()
        with patch.object(pub, "collect_source", side_effect=AssertionError("read before approval")):
            with self.assertRaisesRegex(pub.Denied, "immutable source snapshot"):
                self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_wrong_destination_tuple_denies_without_source_read(self):
        self.set_reviewed_snapshot(destination_id=456)
        with patch.object(pub, "collect_source", side_effect=AssertionError("read before approval")):
            with self.assertRaisesRegex(pub.Denied, "immutable source snapshot"):
                self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_reviewed_source_policy_revocation_denies_before_second_write(self):
        original = self.fake_api
        def revoke_after_blob(route, method="GET", payload=None):
            result = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs":
                self.set_reviewed_snapshot(destination_id=456)
            return result
        with patch.object(pub, "gh_api", side_effect=revoke_after_blob):
            with self.assertRaises(pub.Denied):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        writes = [r for method, r, _ in self.route_calls if method == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])

    def test_pinned_immutable_source_commit_is_authenticated_before_any_source_write(self):
        self.remote_source_commit = E
        with self.assertRaisesRegex(pub.Denied, "source commit identity"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_mismatched_remote_commit_tree_denies_before_source_read_or_upload(self):
        self.remote_source_tree = E
        with patch.object(pub, "collect_source", side_effect=AssertionError(
                "source must not be read without independently verified tree")):
            with self.assertRaisesRegex(pub.Denied, "source commit tree"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_commit_revalidation_denies_on_remote_tree_flip_before_first_write(self):
        original = self.fake_api
        first = [True]
        def commit_flip(route, method="GET", payload=None):
            if route == f"repos/{pub.SOURCE_REPOSITORY}/git/commits/" + D:
                if first[0]:
                    first[0] = False
                    return original(route, method, payload)
                self.remote_source_tree = E
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=commit_flip):
            with self.assertRaisesRegex(pub.Denied, "source commit tree"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_invalid_source_commit_sha_denies_before_metadata_or_file_read(self):
        for bad in (None, "", "A" * 40, "g" * 40, "0" * 39):
            with self.subTest(bad=bad):
                self.route_calls.clear()
                with self.assertRaises(pub.Denied):
                    pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                self.root, self.expected_tree, bad)
                self.assertEqual(self.route_calls, [])

    def set_snapshot_policy(self, source):
        self.reviewed_snapshot = source
        raw = source.encode("utf-8")
        self.snapshot_sha = hashlib.sha1(
            b"blob " + str(len(raw)).encode("ascii") + bytes([0]) + raw
        ).hexdigest()

    def test_snapshot_manifest_is_independent_of_destination_approval(self):
        # All other source/destination checks pass, but there is no
        # immutable commit/tree authorization in protected source main.
        self.set_snapshot_policy("# no revisions approved\\n".replace("\\n", "\n"))
        with self.assertRaisesRegex(pub.Denied, "not independently approved"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_mismatched_source_commit_tree_or_repository_id_cannot_be_exported(self):
        for line in (
            f"{A} {self.expected_tree} 123\\n",
            f"{D} {A} 123\\n",
            f"{D} {self.expected_tree} 124\\n",
            f"{D} {self.expected_tree} 0\\n",
            f"{D} {self.expected_tree} 123 # unreviewed\\n",
        ):
            with self.subTest(line=line):
                self.route_calls.clear()
                self.set_snapshot_policy(line.replace("\\n", "\n"))
                with self.assertRaises(pub.Denied):
                    self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_duplicate_immutable_snapshot_approval_is_rejected(self):
        line = f"{D} {self.expected_tree} 123\\n".replace("\\n", "\n")
        self.set_snapshot_policy(line + line)
        with self.assertRaisesRegex(pub.Denied, "duplicate"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_forged_snapshot_content_and_blob_sha_cannot_authorize(self):
        self.snapshot_sha = "f" * 40
        with self.assertRaisesRegex(pub.Denied, "blob SHA"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_snapshot_approval_revoked_mid_transfer_denies_next_write(self):
        original = self.fake_api
        def revoke_after_first_blob(route, method="GET", payload=None):
            result = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs":
                self.set_snapshot_policy("# approval revoked\\n".replace("\\n", "\n"))
            return result
        with patch.object(pub, "gh_api", side_effect=revoke_after_first_blob):
            with self.assertRaisesRegex(pub.Denied, "changed during transfer"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertEqual(
            [route for method, route, _ in self.route_calls if method == "POST"],
            ["repos/trusted/ci/git/blobs"])

    def test_source_review_threads_must_be_resolved_before_any_export(self):
        # Required approvals alone do not block unresolved security-review
        # conversations. Missing, malformed and disabled gates deny all writes.
        original = self.fake_api
        for gate in (None, False, {}, {"enabled": False}, {"enabled": "true"}):
            with self.subTest(gate=gate):
                self.route_calls.clear()
                def unprotected_threads(route, method="GET", payload=None):
                    if route == pub.PROTECTED_RULES_ROUTE:
                        self.route_calls.append((method, route, payload))
                        rules = original(route, method, payload)
                        if gate is None:
                            rules.pop("required_conversation_resolution", None)
                        else:
                            rules["required_conversation_resolution"] = gate
                        return rules
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=unprotected_threads):
                    with self.assertRaisesRegex(pub.Denied, "resolved review conversations"):
                        self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_source_branch_protection_must_enforce_admins_and_strict_ci(self):
        failures = (
            {"enforce_admins": {"enabled": False},
             "required_status_checks": {"strict": True, "contexts": ["ci"]}},
            {"enforce_admins": {"enabled": True},
             "required_status_checks": None},
            {"enforce_admins": {"enabled": True},
             "required_status_checks": {"strict": False, "contexts": ["ci"]}},
            {"enforce_admins": {"enabled": True},
             "required_status_checks": {"strict": True, "contexts": []}},
        )
        original = self.fake_api
        for response in failures:
            with self.subTest(response=response):
                self.route_calls.clear()
                def bypassable_main(route, method="GET", payload=None):
                    if route == pub.PROTECTED_RULES_ROUTE:
                        self.route_calls.append((method, route, payload))
                        return response
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=bypassable_main):
                    with self.assertRaises(pub.Denied):
                        pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                    self.root, self.expected_tree, D)
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_protected_codeowners_must_cover_export_and_source_snapshot_policy(self):
        baseline = self.codeowners_text
        cases = (
            baseline.replace(
                "/.github/private-ci-approved-source-snapshots.txt @ORESoftware\n", ""),
            baseline.replace(
                "/scripts/publish-private-ci-source.py @ORESoftware\n",
                "/scripts/publish-private-ci-source.py @Unreviewed\n"),
            baseline + "* @Unreviewed\n",
            baseline + "/scripts/publish-private-ci-source.py @Unreviewed\n",
            "# no reviewed owners\n",
        )
        for content in cases:
            with self.subTest(content=content[-100:]):
                self.route_calls.clear()
                self.codeowners_text = content
                with patch.object(pub, "collect_source",
                                  side_effect=AssertionError("unreviewed source read")):
                    with self.assertRaisesRegex(pub.Denied, "CODEOWNER"):
                        self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))
        self.codeowners_text = baseline

    def test_protected_codeowners_digest_is_not_caller_controlled(self):
        self.codeowners_fake_sha = "f" * 40
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("unreviewed source read")):
            with self.assertRaisesRegex(pub.Denied, "CODEOWNERS digest"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_github_codeowners_validation_errors_fail_before_source_read(self):
        invalid = [
            {"line": 1, "kind": "Invalid owner",
             "source": "/.github/CODEOWNERS @ORESoftware"},
        ]
        self.codeowners_errors = invalid
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read")):
            with self.assertRaisesRegex(pub.Denied, "invalid according to GitHub"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_github_codeowners_error_list_must_be_valid(self):
        self.codeowners_errors = None
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read")):
            with self.assertRaisesRegex(pub.Denied, "invalid according to GitHub"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_security_owner_admin_role_is_accepted(self):
        self.codeowner_permission = "admin"
        self.publish()
        self.assertTrue(any(method == "POST" for method, _, _ in self.route_calls))

    def test_github_owner_admission_endpoints_must_be_available(self):
        original = self.fake_api
        for endpoint in (pub.at_ref(pub.CODEOWNERS_ERRORS_ROUTE, A),
                         pub.CODEOWNER_PERMISSION_ROUTE):
            with self.subTest(endpoint=endpoint):
                self.route_calls.clear()
                def missing_admission(request, method="GET", payload=None):
                    if request == endpoint:
                        raise pub.Denied("required GitHub owner metadata unavailable")
                    return original(request, method, payload)
                with patch.object(pub, "gh_api", side_effect=missing_admission):
                    with patch.object(pub, "collect_source",
                                      side_effect=AssertionError("unauthorized source read")):
                        with self.assertRaisesRegex(pub.Denied, "owner metadata unavailable"):
                            pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                        self.root, self.expected_tree, D)
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_security_codeowner_requires_live_write_permission(self):
        cases = [
            ("read", "ORESoftware", "User"),
            ("none", "ORESoftware", "User"),
            ("triage", "ORESoftware", "User"),
            ("write", "impostor", "User"),
            ("write", "ORESoftware", "Organization"),
            (None, "ORESoftware", "User"),
        ]
        for permission, login, owner_type in cases:
            with self.subTest(permission=permission, login=login):
                self.route_calls.clear()
                self.codeowner_permission = permission
                self.codeowner_login = login
                self.codeowner_type = owner_type
                with patch.object(pub, "collect_source",
                                  side_effect=AssertionError("private source read")):
                    with self.assertRaisesRegex(pub.Denied, "write access"):
                        self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_codeowner_write_access_revocation_blocks_later_export_writes(self):
        original = self.fake_api
        def revoke_after_first_blob(route, method="GET", payload=None):
            result = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs" and method == "POST":
                self.codeowner_permission = "read"
            return result
        with patch.object(pub, "gh_api", side_effect=revoke_after_first_blob):
            with self.assertRaisesRegex(pub.Denied, "CODEOWNER lacks"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        writes = [route for method, route, _ in self.route_calls if method == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])
        self.assertNotIn("repos/trusted/ci/git/refs", writes)

    def test_codeowners_validation_revocation_blocks_later_export_writes(self):
        original = self.fake_api
        def invalidate_after_first_blob(route, method="GET", payload=None):
            result = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs" and method == "POST":
                self.codeowners_errors = [{"line": 1, "kind": "Invalid owner"}]
            return result
        with patch.object(pub, "gh_api", side_effect=invalidate_after_first_blob):
            with self.assertRaisesRegex(pub.Denied, "invalid according to GitHub"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        writes = [route for method, route, _ in self.route_calls if method == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])
        self.assertNotIn("repos/trusted/ci/git/refs", writes)

    def test_source_review_enforcement_requires_codeowners_and_no_bypass(self):
        overrides = (
            {"required_approving_review_count": 0},
            {"require_code_owner_reviews": False},
            {"dismiss_stale_reviews": False},
            {"bypass_pull_request_allowances": {"users": [{"login": "bypass"}]}},
        )
        original = self.fake_api
        for override in overrides:
            with self.subTest(override=override):
                self.route_calls.clear()
                def weak_reviews(route, method="GET", payload=None):
                    if route == pub.PROTECTED_REVIEWS_ROUTE:
                        self.route_calls.append((method, route, payload))
                        good = dict(required_approving_review_count=1,
                                    require_code_owner_reviews=True,
                                    dismiss_stale_reviews=True,
                                    bypass_pull_request_allowances={})
                        good.update(override)
                        return good
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=weak_reviews):
                    with self.assertRaises(pub.Denied):
                        pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                    self.root, self.expected_tree, D)
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_unprotected_source_main_denies_without_source_write(self):
        self.source_protected = [False] * 100
        with self.assertRaisesRegex(pub.Denied, "main branch is not protected"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_source_identity_and_visibility_denied_before_any_write(self):
        cases = (
            ("source_identity", "attacker/oreslang"),
            ("source_ids", 1400792275),
            ("source_ids", True),
            ("source_private", False),
            ("source_visibility", "public"),
        )
        for attribute, value in cases:
            with self.subTest(attribute=attribute, value=value):
                self.route_calls.clear()
                original = getattr(self, attribute)
                setattr(self, attribute, [value] * 100)
                try:
                    with self.assertRaisesRegex(pub.Denied, "source repository identity"):
                        self.publish()
                    self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))
                finally:
                    setattr(self, attribute, original)

    def test_protected_main_revision_change_denies_next_source_write(self):
        # A reviewed policy can be replaced by a later main commit after
        # initialization. The transfer must not silently switch authorities.
        original = self.fake_api
        def change_main_after_blob(route, method="GET", payload=None):
            response = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs":
                self.source_main_shas = [B] * 100
            return response
        with patch.object(pub, "gh_api", side_effect=change_main_after_blob):
            with self.assertRaisesRegex(pub.Denied, "main changed during transfer"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertEqual([route for method, route, _ in self.route_calls
                          if method == "POST"], ["repos/trusted/ci/git/blobs"])

    def test_source_branch_protection_revoked_before_first_git_write(self):
        self.source_protected = [True, False] + [False] * 98
        with self.assertRaisesRegex(pub.Denied, "main branch is not protected"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_only_exact_private_repo_write_routes_and_new_ref(self):
        sha, count = self.publish()
        self.assertEqual((sha, count), (C, 1))
        writes = [(m, r, p) for m, r, p in self.route_calls if m == "POST"]
        self.assertEqual([r for _, r, _ in writes], [
            "repos/trusted/ci/git/blobs", "repos/trusted/ci/git/trees",
            "repos/trusted/ci/git/trees", "repos/trusted/ci/git/commits",
            "repos/trusted/ci/git/refs", "repos/trusted/ci/git/refs"])
        self.assertEqual(writes[-1][2]["ref"], "refs/heads/" + TEST_BRANCH)
        self.assertEqual(writes[1][2]["tree"][0]["path"], "hello.ores")
        self.assertNotIn("base_tree", writes[1][2])
        self.assertEqual(writes[2][2]["tree"], [
            {"path": "private-oreslang-source", "mode": "040000",
             "type": "tree", "sha": self.expected_tree}])
        self.assertEqual(writes[2][2]["base_tree"], B)
        self.assertEqual(writes[3][2]["tree"], E)
        self.assertEqual(writes[3][2]["message"].splitlines(), [
            f"ci: exact private Oreslang tree {D} tree {self.expected_tree}",
            f"carrier-base {A} tree {B}",
            f"source-approval-blob {self.snapshot_sha}",
            f"carrier-approval-blob {self.carrier_snapshot_sha}",
            "carrier-ruleset-id 777",
        ])
        self.assertTrue(all(r.startswith("repos/trusted/ci") for _, r, _ in writes))

    def test_post_readback_public_visibility_denies_success(self):
        original = self.fake_api
        def go_public_after_root_readback(route, method="GET", payload=None):
            result = original(route, method, payload)
            if route == "repos/trusted/ci/git/trees/" + E:
                self.visibility[0] = "public"
            return result
        with patch.object(pub, "gh_api", side_effect=go_public_after_root_readback):
            with self.assertRaisesRegex(pub.Denied, "private visibility"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertTrue(any(m == "POST" and r.endswith("/git/refs")
                            for m, r, _ in self.route_calls))

    def test_post_readback_protected_policy_revocation_denies_success(self):
        original = self.fake_api
        def revoke_policy_after_root_readback(route, method="GET", payload=None):
            result = original(route, method, payload)
            if route == "repos/trusted/ci/git/trees/" + E:
                self.protected_policy_sha = "f" * 40
            return result
        with patch.object(pub, "gh_api", side_effect=revoke_policy_after_root_readback):
            with self.assertRaisesRegex(pub.Denied, "not approved on protected source main"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertTrue(any(m == "POST" and r.endswith("/git/refs")
                            for m, r, _ in self.route_calls))

    def test_malformed_nested_git_metadata_is_denied_not_crash(self):
        bad_routes = (
            "repos/trusted/ci/git/ref/heads/main",
            "repos/trusted/ci/git/commits/" + A,
            "repos/trusted/ci/git/refs",
            "repos/trusted/ci/git/ref/heads/" + TEST_BRANCH,
            "repos/trusted/ci/git/commits/" + C,
        )
        original = self.fake_api
        for route in bad_routes:
            with self.subTest(route=route):
                self.route_calls.clear()
                def invalid_shape(request, method="GET", payload=None):
                    if request == route:
                        self.route_calls.append((method, request, payload))
                        response = original(request, method, payload)
                        member = "tree" if "/git/commits/" in request else "object"
                        return dict(response, **{member: None})
                    return original(request, method, payload)
                with patch.object(pub, "gh_api", side_effect=invalid_shape):
                    with self.assertRaisesRegex(pub.Denied, "malformed object metadata|branch readback identity"):
                        pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                    self.root, self.expected_tree, D)

    def test_carrier_main_commit_readback_rejects_forged_sha(self):
        original = self.fake_api
        def wrong_main_commit(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/commits/" + A:
                self.route_calls.append((method, route, payload))
                return {"sha": B, "tree": {"sha": B}}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=wrong_main_commit):
            with self.assertRaisesRegex(pub.Denied, "main commit identity"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_post_publish_ref_identity_and_object_type_must_match(self):
        original = self.fake_api
        for ref, kind in (("refs/heads/wrong", "commit"),
                          ("refs/heads/" + TEST_BRANCH, "blob")):
            with self.subTest(ref=ref, kind=kind):
                self.route_calls.clear()
                def wrong_ref(route, method="GET", payload=None):
                    if route == "repos/trusted/ci/git/ref/heads/" + TEST_BRANCH:
                        self.route_calls.append((method, route, payload))
                        return {"ref": ref, "object": {"sha": C, "type": kind}}
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=wrong_ref):
                    with self.assertRaisesRegex(pub.Denied, "branch readback identity"):
                        pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                    self.root, self.expected_tree, D)

    def test_post_publish_commit_and_root_tree_shas_must_match(self):
        original = self.fake_api
        for target in ("commit", "tree"):
            with self.subTest(target=target):
                self.route_calls.clear()
                def wrong_identity(route, method="GET", payload=None):
                    if target == "commit" and route == "repos/trusted/ci/git/commits/" + C:
                        self.route_calls.append((method, route, payload))
                        return {"sha": A, "tree": {"sha": E}}
                    if target == "tree" and route == "repos/trusted/ci/git/trees/" + E:
                        response = original(route, method, payload)
                        return dict(response, sha=B)
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=wrong_identity):
                    with self.assertRaisesRegex(pub.Denied,
                                                "commit readback identity|root tree readback identity"):
                        pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                    self.root, self.expected_tree, D)

    def test_created_branch_confirmation_must_point_to_commit(self):
        original = self.fake_api
        def changed_ref(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/refs":
                self.route_calls.append((method, route, payload))
                return {"ref": "refs/heads/" + TEST_BRANCH,
                        "object": {"sha": A}}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=changed_ref):
            with self.assertRaisesRegex(pub.Denied, "created CI branch"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)

    def test_branch_readback_must_point_to_created_commit(self):
        original = self.fake_api
        def changed_ref(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/ref/heads/" + TEST_BRANCH:
                self.route_calls.append((method, route, payload))
                return {"object": {"sha": A}}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=changed_ref):
            with self.assertRaisesRegex(pub.Denied, "branch readback"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)

    def test_branch_commit_readback_must_match_published_tree(self):
        original = self.fake_api
        def wrong_commit_tree(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/commits/" + C:
                self.route_calls.append((method, route, payload))
                return {"sha": C, "tree": {"sha": B}}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=wrong_commit_tree):
            with self.assertRaisesRegex(pub.Denied, "commit tree differs"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)

    def test_committed_subtree_readback_must_match_pinned_source(self):
        original = self.fake_api
        def wrong_root_tree(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/trees/" + E:
                self.route_calls.append((method, route, payload))
                return {"sha": E, "truncated": False,
                        "tree": [{"path": pub.PREFIX, "mode": "040000",
                                  "type": "tree", "sha": B}]}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=wrong_root_tree):
            with self.assertRaisesRegex(pub.Denied, "committed CI source subtree"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)

    def test_truncated_or_unknown_git_tree_readback_is_denied(self):
        original = self.fake_api
        for truncated in (True, None, "false"):
            with self.subTest(truncated=truncated):
                self.route_calls.clear()
                def incomplete_tree(route, method="GET", payload=None):
                    if route == "repos/trusted/ci/git/trees/" + E:
                        self.route_calls.append((method, route, payload))
                        return {"sha": E, "truncated": truncated,
                                "tree": [{"path": pub.PREFIX, "mode": "040000",
                                          "type": "tree", "sha": self.expected_tree}]}
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=incomplete_tree):
                    with self.assertRaisesRegex(pub.Denied, "committed CI source subtree"):
                        pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                    self.root, self.expected_tree, D)

    def test_committed_subtree_must_not_have_duplicate_entries(self):
        original = self.fake_api
        def ambiguous_root_tree(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/trees/" + E:
                self.route_calls.append((method, route, payload))
                item = {"path": pub.PREFIX, "mode": "040000", "type": "tree",
                        "sha": self.expected_tree}
                return {"sha": E, "truncated": False, "tree": [item, dict(item)]}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=ambiguous_root_tree):
            with self.assertRaisesRegex(pub.Denied, "committed CI source subtree"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)

    def test_existing_stale_files_cannot_survive_clean_source_snapshot(self):
        # Assume base_tree contains a stale private-oreslang-source/secret.ores.
        # A new isolated source tree MUST NOT be based on that default tree.
        (self.source / "current.ores").write_text("new source")
        self.expected_tree = pub.source_tree_sha(pub.collect_source(self.source, self.root))
        self.set_reviewed_snapshot()
        self.publish()
        tree_writes = [payload for method, route, payload in self.route_calls
                       if method == "POST" and route.endswith("/git/trees")]
        self.assertEqual(len(tree_writes), 2)
        self.assertNotIn("base_tree", tree_writes[0])
        self.assertEqual([item["path"] for item in tree_writes[0]["tree"]],
                         ["current.ores", "hello.ores"])
        self.assertEqual(tree_writes[1]["tree"], [
            {"path": pub.PREFIX, "mode": "040000", "type": "tree", "sha": self.expected_tree}])
        self.assertEqual(tree_writes[1]["base_tree"], B)

    def test_bulk_plan_is_bounded_and_binary_never_inlined(self):
        files = [(f"src/file-{i:03}.ores", b"x" * 8192, "100644")
                 for i in range(70)]
        files[35] = ("src/file-035.ores", b"\xff\x00", "100644")
        batches = pub.prepare_source_tree_batches(files)
        self.assertGreater(len(batches), 1)
        self.assertEqual(sum(map(len, batches)), 70)
        self.assertEqual(batches[0][0][3], "x" * 8192)
        self.assertIsNone([row for batch in batches for row in batch
                           if row[0] == "src/file-035.ores"][0][3])
        self.assertTrue(all(len(batch) <= pub.TREE_BATCH_MAX_ENTRIES
                            for batch in batches))
        self.assertTrue(all(
            sum((len(data) if text is not None else 40) + len(rel.encode("utf-8")) + 128
                for rel, data, _, text in batch) <= pub.TREE_BATCH_MAX_BYTES
            for batch in batches if len(batch) > 1))

    def test_escaped_json_source_is_bounded_before_git_tree_upload(self):
        # Raw UTF-8 length can underestimate serialized JSON request size
        # by sixfold. Neither a single escaped file nor a batch may bypass
        # the 256-KiB request-size cap.
        examples = (
            bytes([1]) * 100000,
            bytes([92]) * 100000,
            bytes([34]) * 100000,
            ("é" * 50000).encode("utf-8"),
            ("🚀" * 25000).encode("utf-8"),
        )
        for hostile in examples:
            with self.subTest(prefix=hostile[:12]):
                files = [
                    (f"nested/file-{i:02d}.ores",
                     hostile if i == 0 else b"simple", "100644")
                    for i in range(16)
                ]
                batches = pub.prepare_source_tree_batches(files)
                self.assertEqual(sum(map(len, batches)), len(files))
                for batch in batches:
                    elements = []
                    for rel, data, mode, as_text in batch:
                        item = {"path": rel, "mode": mode, "type": "blob"}
                        if as_text is None:
                            item["sha"] = hashlib.sha1(
                                b"blob " + str(len(data)).encode("ascii")
                                + bytes([0]) + data).hexdigest()
                        else:
                            item["content"] = as_text
                        elements.append(item)
                    json_size = len(json.dumps({"tree": elements}).encode("utf-8"))
                    self.assertLessEqual(json_size, pub.TREE_BATCH_MAX_BYTES)
                    self.assertLessEqual(len(batch), pub.TREE_BATCH_MAX_ENTRIES)
        large_control = [(f"f-{i:02d}",
                          bytes([1]) * 100000 if i == 0 else b"x", "100644")
                         for i in range(16)]
        batches = pub.prepare_source_tree_batches(large_control)
        self.assertIsNone(batches[0][0][3], "escaped content needs a verified blob")

    def test_escape_heavy_text_uses_blob_and_preserves_api_budget(self):
        for i in range(15):
            (self.source / f"tiny-{i:02d}.ores").write_text("safe")
        (self.source / "control.ores").write_bytes(bytes([1]) * 100000)
        files = pub.collect_source(self.source, self.root)
        self.expected_tree = pub.source_tree_sha(files)
        self.set_reviewed_snapshot()
        batches = pub.prepare_source_tree_batches(files)
        self.assertEqual(sum(len(batch) for batch in batches), len(files))
        self.assertEqual(sum(text is None for batch in batches
                             for _, _, _, text in batch), 1)
        self.api_core_remaining = 183
        with self.assertRaisesRegex(pub.Denied, "insufficient GitHub core API budget"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))
        self.route_calls.clear()
        self.api_core_remaining = 184
        sha, count = self.publish()
        self.assertEqual((sha, count), (C, len(files)))
        uploads = [payload for method, route, payload in self.route_calls
                   if method == "POST" and route.endswith("/git/blobs")]
        self.assertEqual(len(uploads), 1)
        self.assertEqual(base64.b64decode(uploads[0]["content"]), bytes([1]) * 100000)

    def test_many_file_snapshot_batches_reauthorize_and_match_pinned_tree(self):
        for i in range(140):
            (self.source / f"many-{i:03}.ores").write_text("pub fnc f(): int { return 42; }")
        self.expected_tree = pub.source_tree_sha(pub.collect_source(self.source, self.root))
        self.set_reviewed_snapshot()
        files = pub.collect_source(self.source, self.root)
        planned = pub.prepare_source_tree_batches(files)
        self.assertGreater(len(planned), 1)
        self.api_core_remaining = 24 * max(1, len(planned) - 1) + 160
        partial = []
        original = self.fake_api

        def bulk_api(route, method="GET", payload=None):
            if (route == "repos/trusted/ci/git/trees" and method == "POST"
                    and payload.get("base_tree") != B):
                self.route_calls.append((method, route, payload))
                partial.append(payload)
                return {"sha": self.expected_tree if len(partial) == len(planned)
                        else f"{len(partial):040x}"}
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=bulk_api):
            sha, count = pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                     self.root, self.expected_tree, D)
        self.assertEqual((sha, count), (C, 141))
        self.assertEqual(len(partial), len(planned))
        self.assertNotIn("base_tree", partial[0])
        self.assertEqual(partial[1]["base_tree"], f"{1:040x}")
        self.assertTrue(all("content" in item and "sha" not in item
                            for request in partial for item in request["tree"]))
        self.assertFalse(any(route.endswith("/git/blobs")
                             for method, route, _ in self.route_calls if method == "POST"))

    def test_bulk_snapshot_policy_revocation_blocks_next_tree_write(self):
        for i in range(70):
            (self.source / f"many-{i:03}.ores").write_text("safe")
        self.expected_tree = pub.source_tree_sha(pub.collect_source(self.source, self.root))
        self.set_reviewed_snapshot()
        original = self.fake_api
        first_tree = []

        def revoke_after_first_tree(route, method="GET", payload=None):
            if (route == "repos/trusted/ci/git/trees" and method == "POST"
                    and payload.get("base_tree") != B):
                self.route_calls.append((method, route, payload))
                first_tree.append(payload)
                if len(first_tree) == 1:
                    self.reviewed_snapshot = "# approval revoked\\n"
                return {"sha": f"{len(first_tree):040x}"}
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=revoke_after_first_tree):
            with self.assertRaises(pub.Denied):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertEqual(len(first_tree), 1)
        self.assertFalse(any(route.endswith("/git/refs")
                             for method, route, _ in self.route_calls if method == "POST"))

    def test_failures_at_every_pre_ref_write_do_not_create_ci_branch(self):
        # Inject an authenticated API failure at each of the four writes
        # preceding ref creation: blob, isolated tree, carrier root tree,
        # and commit. No branch can be published after any one fails.
        for fail_at in range(1, 5):
            with self.subTest(fail_at=fail_at):
                self.route_calls.clear()
                attempted = []
                original = self.fake_api

                def fault(route, method="GET", payload=None):
                    if method == "POST":
                        attempted.append(route)
                        if len(attempted) == fail_at:
                            self.route_calls.append((method, route, payload))
                            raise pub.Denied("injected GitHub API failure")
                    return original(route, method, payload)

                with patch.object(pub, "gh_api", side_effect=fault):
                    with self.assertRaisesRegex(pub.Denied, "injected GitHub API failure"):
                        pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                    self.root, self.expected_tree, D)
                self.assertEqual(len(attempted), fail_at)
                self.assertFalse(any(route.endswith("/git/refs")
                                     for route in attempted),
                                 "partial source objects must never publish a CI ref")

    def test_ref_creation_failure_never_reports_success(self):
        # GitHub might reject ref creation after all trees/commit are made;
        # this must fail closed and never report PRIVATE_CI_SNAPSHOT_CREATED.
        attempted = []
        original = self.fake_api

        def ref_failure(route, method="GET", payload=None):
            if method == "POST":
                attempted.append(route)
                if route == "repos/trusted/ci/git/refs":
                    self.route_calls.append((method, route, payload))
                    raise pub.Denied("injected ref failure")
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=ref_failure):
            with self.assertRaisesRegex(pub.Denied, "injected ref failure"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertEqual(attempted[-1], "repos/trusted/ci/git/refs")
        self.assertFalse(any(method == "GET"
                             and route == "repos/trusted/ci/git/ref/heads/" + TEST_BRANCH
                             for method, route, _ in self.route_calls))

    def test_bulk_carrier_codeowner_revocation_blocks_next_batch(self):
        # Approval can disappear between two inline tree POSTs. The first
        # isolated partial tree cannot justify publishing the full snapshot.
        for i in range(70):
            (self.source / f"revocation-{i:03}.ores").write_text("safe")
        self.expected_tree = pub.source_tree_sha(pub.collect_source(self.source, self.root))
        self.set_reviewed_snapshot()
        batches = pub.prepare_source_tree_batches(pub.collect_source(self.source, self.root))
        self.assertGreater(len(batches), 1)
        attempted_trees = []
        original = self.fake_api

        def revoke(route, method="GET", payload=None):
            response = original(route, method, payload)
            if route == "repos/trusted/ci/git/trees" and method == "POST":
                attempted_trees.append(route)
                if len(attempted_trees) == 1:
                    self.carrier_codeowners_errors = [{"line": 2, "message": "review revoked"}]
            return response

        with patch.object(pub, "gh_api", side_effect=revoke):
            with self.assertRaisesRegex(pub.Denied, "validation errors"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertEqual(len(attempted_trees), 1)
        self.assertFalse(any(method == "POST" and route == "repos/trusted/ci/git/refs"
                             for method, route, _ in self.route_calls))

    def test_deterministic_fuzz_batch_contents_and_serialized_request_bound(self):
        # Exercise GitHub's actual JSON serialization model, not merely
        # unescaped source length. Every file must be retained exactly once,
        # without changing bytes or executable bits across the batching plan.
        import random
        import json
        rng = random.Random(0xC1A55AFE)
        cases = 180
        for scenario in range(cases):
            count = (1, 15, 16, 17, 63, 64, 65, 97, 160)[scenario % 9]
            files = []
            for index in range(count):
                choice = rng.randrange(12)
                if choice == 0:
                    raw = bytes([1]) * rng.randrange(1, 40_000)
                elif choice == 1:
                    raw = (("🚀" * rng.randrange(1, 4000)).encode("utf-8"))
                elif choice == 2:
                    raw = (chr(92) + chr(34)).encode("utf-8") * rng.randrange(1, 12_000)
                elif choice == 3:
                    raw = bytes([0, 255, rng.randrange(256)])
                elif choice == 4:
                    raw = b"x" * rng.randrange(130_000, 138_000)
                else:
                    raw = (f"hello-{scenario}-{index}-".encode("utf-8")
                           * rng.randrange(0, 120))
                rel = f"nested/{scenario:03d}/item-{index:04d}.ores"
                files.append((rel, raw, rng.choice(("100644", "100755"))))
            batches = pub.prepare_source_tree_batches(files)
            self.assertEqual([row[:3] for batch in batches for row in batch], files)
            self.assertTrue(all(1 <= len(batch) <= pub.TREE_BATCH_MAX_ENTRIES
                                for batch in batches))
            for batch in batches:
                elements = []
                for rel, data, mode, as_text in batch:
                    entry = {"path": rel, "mode": mode, "type": "blob"}
                    if as_text is not None:
                        self.assertEqual(as_text.encode("utf-8"), data)
                        self.assertNotIn(bytes([0]), data)
                        entry["content"] = as_text
                    else:
                        entry["sha"] = hashlib.sha1(
                            b"blob " + str(len(data)).encode("ascii") + bytes([0]) + data
                        ).hexdigest()
                    elements.append(entry)
                payload = {"tree": elements, "base_tree": "a" * 40}
                encoded = json.dumps(payload).encode("utf-8")
                self.assertLessEqual(
                    len(encoded), pub.TREE_BATCH_MAX_BYTES,
                    f"scenario={scenario} escaped Git Trees API body exceeded limit"
                )

    def test_git_tree_hash_rejects_file_directory_collisions_in_both_orders(self):
        # A file and a directory cannot occupy the same Git tree name.
        # Earlier versions either erased the directory silently or raised
        # AttributeError, depending on the order of the source entries.
        directory_first = [
            ("nested/child.ores", b"inside", "100644"),
            ("nested", b"outside", "100644"),
        ]
        file_first = list(reversed(directory_first))
        for entries in (directory_first, file_first):
            with self.subTest(entries=entries):
                with self.assertRaisesRegex(pub.Denied, "conflicting"):
                    pub.source_tree_sha(entries)

    def test_git_tree_hash_rejects_duplicate_and_ambiguous_paths(self):
        cases = (
            [("src/a.ores", b"one", "100644"),
             ("src/a.ores", b"two", "100755")],
            [("src//a.ores", b"ambiguous", "100644")],
            [("src/../other.ores", b"traversal", "100644")],
            [(".git/config", b"untracked", "100644")],
            [("", b"empty path", "100644")],
            [("valid.ores", b"ok", "100666")],
        )
        for entries in cases:
            with self.subTest(entries=entries):
                with self.assertRaises(pub.Denied):
                    pub.source_tree_sha(entries)

    def test_git_tree_hash_rejects_control_and_backslash_paths(self):
        # The collector forbids these paths; direct manifest callers must
        # not compute a seemingly valid Git tree digest for them either.
        invalid_names = (
            "path" + chr(0) + "secret.ores",
            "nested" + chr(10) + "file.ores",
            "newline" + chr(13) + "file.ores",
            "control" + chr(1) + "file.ores",
            "del" + chr(127) + "file.ores",
            "src" + chr(92) + "secret.ores",
        )
        for name in invalid_names:
            with self.subTest(path=repr(name)):
                with self.assertRaisesRegex(pub.Denied, "invalid Git tree path"):
                    pub.source_tree_sha([(name, b"synthetic", "100644")])

    def test_git_tree_hash_rejects_non_utf8_surrogate_without_crashing(self):
        # Undecodable surrogate code points must return the stable denial
        # error, never an unhandled UnicodeEncodeError traceback.
        with self.assertRaisesRegex(pub.Denied, "invalid UTF-8 Git tree path"):
            pub.source_tree_sha([("path" + chr(0xD800) + ".ores",
                                  b"synthetic", "100644")])

    def test_git_tree_hash_preserves_nested_files_and_executable_modes(self):
        files = [
            ("nested/child.ores", b"one", "100644"),
            ("nested/other.ores", b"two", "100755"),
            ("root.ores", b"three", "100644"),
        ]
        baseline = pub.source_tree_sha(files)
        self.assertRegex(baseline, r"^[a-f0-9]{40}$")
        self.assertEqual(baseline, pub.source_tree_sha(list(reversed(files))))
        self.assertNotEqual(baseline, pub.source_tree_sha([
            (path, data, "100644") for path, data, _ in files
        ]))

    def test_git_tree_sha_matches_known_git_write_tree_result(self):
        # Verified independently with git init, git add, git write-tree
        # (main.ores contains hello\n; nested/file.ores contains world\n
        # and has executable mode 100755).
        files = [
            ("main.ores", b"hello\n", "100644"),
            ("nested/file.ores", b"world\n", "100755"),
        ]
        self.assertEqual(pub.source_tree_sha(files),
                         "6440ebf7d6ce11004a61c53fde672c98a19e1e52")

    def test_invalid_expected_tree_rejected_before_preflight_or_upload(self):
        for invalid in (None, "", "0" * 39, "g" * 40, "A" * 40):
            with self.subTest(invalid=invalid):
                self.route_calls.clear()
                with self.assertRaises(pub.Denied):
                    pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                self.root, invalid, D)
                self.assertEqual(self.route_calls, [])

    def test_wrong_pinned_tree_rejects_before_any_source_upload(self):
        self.expected_tree = "f" * 40
        self.set_reviewed_snapshot()
        with self.assertRaisesRegex(pub.Denied, "source snapshot Git tree"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_wrong_destination_source_tree_rejects_before_commit(self):
        original = self.fake_api
        def wrong_tree(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/trees" and "base_tree" not in payload:
                self.route_calls.append((method, route, payload))
                return {"sha": D}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=wrong_tree):
            with self.assertRaisesRegex(pub.Denied, "destination source subtree"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH, self.root,
                            self.expected_tree, D)
        self.assertFalse(any(r.endswith("/git/commits") or r.endswith("/git/refs")
                             for m, r, _ in self.route_calls if m == "POST"))

    def test_git_tree_hash_is_sensitive_to_file_mode_and_nested_paths(self):
        baseline = self.expected_tree
        nested = self.source / "nested"
        nested.mkdir()
        child = nested / "child.ores"
        child.write_text("hello")
        files = pub.collect_source(self.source, self.root)
        nested_hash = pub.source_tree_sha(files)
        self.assertNotEqual(baseline, nested_hash)
        child.chmod(0o755)
        changed_mode_hash = pub.source_tree_sha(pub.collect_source(self.source, self.root))
        self.assertNotEqual(nested_hash, changed_mode_hash)

    def test_unmerged_branch_policy_cannot_authorize_source_export(self):
        # Local PR checkout contains an approval, but protected source main
        # does not. No source bytes may be sent.
        self.protected_policy_sha = "f" * 40
        with self.assertRaisesRegex(pub.Denied, "not approved on protected source main"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_missing_or_malformed_protected_main_metadata_is_denied(self):
        original = self.fake_api
        for wrong in ({}, {"type": "dir", "sha": self.protected_policy_sha},
                      {"type": "file", "sha": None}):
            with self.subTest(wrong=wrong):
                self.route_calls.clear()
                def untrusted_main(route, method="GET", payload=None):
                    if route == pub.at_ref(pub.PROTECTED_POLICY_ROUTE, A):
                        self.route_calls.append((method, route, payload))
                        return wrong
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=untrusted_main):
                    with self.assertRaises(pub.Denied):
                        pub.publish("trusted/ci", self.source,
                                    TEST_BRANCH, self.root, self.expected_tree, D)
                self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_protected_main_revocation_blocks_next_git_write(self):
        original = self.fake_api
        def revoke_main_after_first_blob(route, method="GET", payload=None):
            response = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs":
                self.protected_policy_sha = "f" * 40
            return response
        with patch.object(pub, "gh_api", side_effect=revoke_main_after_first_blob):
            with self.assertRaisesRegex(pub.Denied, "not approved on protected source main"):
                pub.publish("trusted/ci", self.source,
                            TEST_BRANCH, self.root, self.expected_tree, D)
        self.assertEqual([route for method, route, _ in self.route_calls if method == "POST"],
                         ["repos/trusted/ci/git/blobs"])

    def test_public_visibility_aborts_before_any_write(self):
        self.visibility = ["public"]
        with self.assertRaises(pub.Denied):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_visibility_flip_aborts_before_next_write(self):
        self.visibility = ["private", "private", "public"]
        with self.assertRaises(pub.Denied):
            self.publish()
        self.assertEqual([r for m, r, _ in self.route_calls if m == "POST"],
                         ["repos/trusted/ci/git/blobs"])


    def test_missing_invalid_and_replaced_numeric_identity_fail_closed(self):
        for invalid in (None, 0, -1, True, "123"):
            with self.subTest(invalid=invalid):
                self.route_calls.clear()
                self.repository_ids = [invalid] + [123] * 10
                with self.assertRaisesRegex(pub.Denied, "numeric repository identity"):
                    self.publish()
                self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_preflight_repository_identity_pin_cannot_change_before_source_publish(self):
        # Simulate a valid earlier authorization for a different numeric ID.
        with patch.object(pub, "require_preflight", return_value=321):
            with self.assertRaisesRegex(pub.Denied, "numeric ID differs from reviewed approval policy"):
                self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_missing_archived_or_disabled_status_is_not_treated_as_active(self):
        for state in ("archived", "disabled"):
            with self.subTest(state=state):
                self.route_calls.clear()
                self.repository_ids = [123] * 10
                self.visibility = ["private"] * 10
                self.archived = [None if state == "archived" else False] + [False] * 9
                self.disabled = [None if state == "disabled" else False] + [False] * 9
                with self.assertRaisesRegex(pub.Denied, "archived, disabled"):
                    self.publish()
                self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_private_repo_replacement_during_transfer_aborts_before_next_write(self):
        self.repository_ids = [123, 123, 456] + [123] * 10
        with self.assertRaisesRegex(pub.Denied, "numeric repository identity"):
            self.publish()
        self.assertEqual([r for m, r, _ in self.route_calls if m == "POST"],
                         ["repos/trusted/ci/git/blobs"])

    def test_initial_archived_or_disabled_private_destination_fails_closed(self):
        for state in ("archived", "disabled"):
            with self.subTest(state=state):
                self.route_calls.clear()
                self.visibility = ["private"] * 10
                self.repository_ids = [123] * 10
                self.archived = [state == "archived"] + [False] * 9
                self.disabled = [state == "disabled"] + [False] * 9
                with self.assertRaisesRegex(pub.Denied, "archived, disabled"):
                    self.publish()
                self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_repository_archive_or_disable_during_transfer_aborts(self):
        for state in ("archived", "disabled"):
            with self.subTest(state=state):
                self.route_calls.clear()
                self.visibility = ["private"] * 10
                self.repository_ids = [123] * 10
                self.archived = [False, False, state == "archived"] + [False] * 7
                self.disabled = [False, False, state == "disabled"] + [False] * 7
                with self.assertRaisesRegex(pub.Denied, "archived, disabled"):
                    self.publish()
                self.assertEqual([r for m, r, _ in self.route_calls if m == "POST"],
                                 ["repos/trusted/ci/git/blobs"])

    def test_mid_transfer_policy_revocation_aborts_without_new_branch(self):
        original = self.fake_api
        def revoke_after_blob(route, method="GET", payload=None):
            result = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs":
                self.approval.write_text("# approval revoked")
            return result
        with patch.object(pub, "gh_api", side_effect=revoke_after_blob):
            with self.assertRaisesRegex(pub.Denied, "approval.*(revoked|changed)"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH, self.root, self.expected_tree, D)
        writes = [r for m, r, _ in self.route_calls if m == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])

    def test_duplicate_policy_entries_fail_before_any_source_upload(self):
        for duplicate in ("trusted/ci 123", "TRUSTED/CI 123", "other/ci 123"):
            with self.subTest(duplicate=duplicate):
                self.route_calls.clear()
                self.approval.write_text("trusted/ci 123\n" + duplicate + "\n")
                with self.assertRaisesRegex(pub.Denied, "duplicate repository names or IDs"):
                    self.publish()
                self.assertFalse(any(method == "POST"
                                     for method, _, _ in self.route_calls))

    def test_policy_numeric_identity_mismatch_blocks_before_source_read(self):
        # A name-only review cannot authorize a recreated repository.
        self.approval.write_text("trusted/ci 456\n")
        # The unreviewed local policy differs from protected-main bytes.
        # This is rejected *before* executing the checkout-local shell guard.
        with self.assertRaisesRegex(pub.Denied, "destination policy is not approved"):
            self.publish()
        self.assertFalse(self.preflight_patch_entry.called)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_name_only_or_malformed_numeric_policy_never_authorizes(self):
        for malformed in (
            "trusted/ci\n", "trusted/ci 0\n", "trusted/ci -1\n",
            "trusted/ci 0123\n", "trusted/ci\t123\n",
            "trusted/ci 123 # misleading comment\n", "trusted/ci 123 \n"
        ):
            with self.subTest(malformed=malformed):
                self.approval.write_text(malformed)
                self.route_calls.clear()
                with self.assertRaisesRegex(pub.Denied, "numeric repository ID"):
                    self.publish()
                self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_initial_unapproved_policy_fails_even_with_stale_preflight(self):
        self.approval.write_text("# reviewer removed the destination")
        with self.assertRaisesRegex(pub.Denied, "revoked or absent"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_symlinked_approval_policy_fails_before_upload(self):
        self.approval.unlink()
        self.approval.symlink_to(self.source / "hello.ores")
        with self.assertRaisesRegex(pub.Denied, "approval policy"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_wrong_repo_and_invalid_branch_rejected_before_preflight(self):
        for repo, branch in [("public/test;evil", TEST_BRANCH),
                             ("trusted/ci", "main"),
                             ("trusted/ci", "refs/heads/main"),
                             ("trusted/ci", "ci/other")]:
            with self.subTest(repo=repo, branch=branch):
                with self.assertRaises(pub.Denied):
                    self.publish(repo, branch)
        self.assertEqual(self.route_calls, [])

    def test_git_invalid_branch_names_deny_before_policy_or_private_reads(self):
        # This regex is deliberately narrower than Git check-ref-format.
        # A trailing .lock, a trailing period and two adjacent periods would
        # fail only at POST /git/refs without an up-front rejection.
        invalid = (
            "ci/oreslang-a..b",
            "ci/oreslang-a.lock",
            "ci/oreslang-a.",
            "ci/oreslang-a..",
            "ci/oreslang-a/b",
            "ci/oreslang-.lock",
        )
        for branch in invalid:
            with self.subTest(branch=branch):
                self.route_calls.clear()
                with patch.object(pub, "checked_policy_fingerprint",
                                  side_effect=AssertionError("policy read too early")):
                    with patch.object(pub, "collect_source",
                                      side_effect=AssertionError("private source read too early")):
                        with self.assertRaisesRegex(
                                pub.Denied, "invalid destination or isolated CI branch"):
                            self.publish(branch=branch)
                self.assertEqual(self.route_calls, [])

    def test_git_valid_isolated_branch_names_pass_syntax_validation(self):
        # The immutable namespace carries both independently approved revisions.
        # Carrier SHA equality is enforced after source-side approval is loaded.
        for carrier in (A, B, E):
            branch = "ci/oreslang-" + D + "-" + carrier
            with self.subTest(branch=branch):
                self.route_calls.clear()
                with patch.object(pub, "checked_policy_fingerprint",
                                  side_effect=pub.Denied("synthetic policy denied")):
                    with self.assertRaisesRegex(pub.Denied, "synthetic policy denied"):
                        self.publish(branch=branch)
                self.assertEqual(self.route_calls, [])

    def test_symlinked_source_rejected_before_upload(self):
        (self.source / "secret").symlink_to(self.root)
        with self.assertRaises(pub.Denied):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_symlinked_directory_rejected_before_upload(self):
        (self.source / "linked").symlink_to(self.root, target_is_directory=True)
        with self.assertRaises(pub.Denied):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_nested_regular_source_files_keep_expected_paths(self):
        directory = self.source / "nested"
        directory.mkdir()
        (directory / "inside.ores").write_text("safe")
        self.expected_tree = pub.source_tree_sha(pub.collect_source(self.source, self.root))
        self.set_reviewed_snapshot()
        _, count = self.publish()
        self.assertEqual(count, 2)
        new_tree = [payload for method, route, payload in self.route_calls
                    if method == "POST" and route.endswith("/git/trees")]
        self.assertEqual(len(new_tree), 2)
        paths = [item["path"] for item in new_tree[0]["tree"]]
        self.assertEqual(paths, ["hello.ores", "nested/inside.ores"])
        self.assertNotIn("base_tree", new_tree[0])
        self.assertEqual(new_tree[1]["tree"][0]["path"], "private-oreslang-source")

    def test_directory_entry_quota_rejects_before_upload(self):
        (self.source / "another.ores").write_text("another")
        with patch.object(pub, "MAX_DIRECTORY_ENTRIES", 1):
            with self.assertRaisesRegex(pub.Denied, "entry count"):
                self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_parent_directory_swap_to_symlink_fails_before_upload(self):
        nested = self.source / "nested"
        nested.mkdir()
        (nested / "inside.ores").write_text("safe")
        outside = self.root / "outside"
        outside.mkdir()
        (outside / "private.ores").write_text("do not export")
        original_open = pub.os.open
        swapped = [False]
        def swap_parent(name, flags, *args, **kwargs):
            if name == "nested" and kwargs.get("dir_fd") is not None and not swapped[0]:
                swapped[0] = True
                nested.rename(self.source / "nested-original")
                nested.symlink_to(outside, target_is_directory=True)
            return original_open(name, flags, *args, **kwargs)
        with patch.object(pub.os, "open", side_effect=swap_parent):
            with self.assertRaises(pub.Denied):
                self.publish()
        self.assertTrue(swapped[0])
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_file_swap_to_symlink_fails_before_upload(self):
        sensitive = self.root / "outside-secret"
        sensitive.write_text("secret")
        in_source = self.source / "hello.ores"
        original_open = pub.os.open
        swapped = [False]
        def swap_file(name, flags, *args, **kwargs):
            if name == "hello.ores" and kwargs.get("dir_fd") is not None and not swapped[0]:
                swapped[0] = True
                in_source.unlink()
                in_source.symlink_to(sensitive)
            return original_open(name, flags, *args, **kwargs)
        with patch.object(pub.os, "open", side_effect=swap_file):
            with self.assertRaises(pub.Denied):
                self.publish()
        self.assertTrue(swapped[0])
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_directory_entry_added_during_snapshot_is_rejected(self):
        # Even a new regular file that was not in the first scandir listing
        # must invalidate the snapshot rather than being silently omitted.
        raw_open = pub.os.open
        changed = [False]

        def add_file_during_read(name, flags, *args, **kwargs):
            if name == "hello.ores" and kwargs.get("dir_fd") is not None and not changed[0]:
                changed[0] = True
                (self.source / "injected.ores").write_text("added after directory scan")
            return raw_open(name, flags, *args, **kwargs)

        with patch.object(pub.os, "open", side_effect=add_file_during_read):
            with self.assertRaisesRegex(pub.Denied, "source directory changed"):
                self.publish()
        self.assertTrue(changed[0])
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_directory_replacement_between_stat_and_open_is_rejected(self):
        # A non-symlink directory swap must not redirect reads to a new inode.
        nested = self.source / "nested"
        nested.mkdir()
        (nested / "original.ores").write_text("original")
        replacement = self.root / "replacement-dir"
        replacement.mkdir()
        (replacement / "other.ores").write_text("different")
        moved = self.root / "moved-original-dir"
        raw_open = pub.os.open
        swapped = [False]

        def replace_directory(name, flags, *args, **kwargs):
            if name == "nested" and kwargs.get("dir_fd") is not None and not swapped[0]:
                swapped[0] = True
                nested.rename(moved)
                replacement.rename(nested)
            return raw_open(name, flags, *args, **kwargs)

        with patch.object(pub.os, "open", side_effect=replace_directory):
            with self.assertRaisesRegex(pub.Denied, "source directory changed"):
                self.publish()
        self.assertTrue(swapped[0])
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_regular_file_replacement_between_stat_and_open_is_rejected(self):
        # A regular-to-regular rename used to evade the previous type check:
        # the descriptor must match the exact inode seen by os.stat.
        original = self.source / "hello.ores"
        alternate = self.root / "replacement.ores"
        alternate.write_text("different private source")
        raw_open = pub.os.open
        swapped = [False]

        def replace_before_open(name, flags, *args, **kwargs):
            if name == "hello.ores" and kwargs.get("dir_fd") is not None and not swapped[0]:
                swapped[0] = True
                alternate.replace(original)
            return raw_open(name, flags, *args, **kwargs)

        with patch.object(pub.os, "open", side_effect=replace_before_open):
            with self.assertRaisesRegex(pub.Denied, "source file changed"):
                self.publish()
        self.assertTrue(swapped[0])
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_same_inode_mutation_between_stat_and_open_is_rejected(self):
        # The original inode may be rewritten in place before it is opened;
        # compare size/mtime/ctime and mode, not only dev+inode.
        original = self.source / "hello.ores"
        raw_open = pub.os.open
        changed = [False]

        def mutate_before_open(name, flags, *args, **kwargs):
            if name == "hello.ores" and kwargs.get("dir_fd") is not None and not changed[0]:
                changed[0] = True
                original.write_text("same inode, different and longer source bytes")
            return raw_open(name, flags, *args, **kwargs)

        with patch.object(pub.os, "open", side_effect=mutate_before_open):
            with self.assertRaisesRegex(pub.Denied, "source file changed"):
                self.publish()
        self.assertTrue(changed[0])
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_file_mutation_during_snapshot_is_rejected_before_upload(self):
        # Wrap the opened source reader and mutate the same inode after read;
        # size or nanosecond timestamps must not silently change.
        raw_fdopen = pub.os.fdopen
        source = self.source / "hello.ores"
        tampered = [False]

        class MutatingReader:
            def __init__(self, wrapped):
                self.wrapped = wrapped
            def __enter__(self):
                return self
            def __exit__(self, typ, value, trace):
                return self.wrapped.__exit__(typ, value, trace)
            def fileno(self):
                return self.wrapped.fileno()
            def read(self, size=-1):
                data = self.wrapped.read(size)
                source.write_text("changed while snapshotting with more content")
                tampered[0] = True
                return data

        def wrap_source_reader(fd, mode, *args, **kwargs):
            stream = raw_fdopen(fd, mode, *args, **kwargs)
            # The approval policy is also opened with fdopen; only the
            # source test file is intentionally mutated.
            import os
            if (Path("/proc/self/fd").is_dir()
                    and os.readlink("/proc/self/fd/" + str(fd)) == str(source)):
                return MutatingReader(stream)
            return stream

        if not Path("/proc/self/fd").is_dir():
            self.skipTest("requires Linux /proc/self/fd for exact source-fd identification")
        with patch.object(pub.os, "fdopen", side_effect=wrap_source_reader):
            with self.assertRaisesRegex(pub.Denied, "changed while snapshotting"):
                self.publish()
        self.assertTrue(tampered[0])
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_hardlink_to_outside_file_fails_before_upload(self):
        sensitive = self.root / "outside-secret"
        sensitive.write_text("secret")
        (self.source / "hardlink.ores").hardlink_to(sensitive)
        with self.assertRaisesRegex(pub.Denied, "hardlinked"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_nonregular_source_fifo_fails_before_upload(self):
        import os
        import stat
        fifo = self.source / "suspicious-fifo"
        os.mkfifo(fifo)
        self.assertTrue(stat.S_ISFIFO(fifo.stat().st_mode))
        with self.assertRaises(pub.Denied):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_policy_symlink_swap_between_check_and_read_rejected(self):
        outside = self.root / "outside-approved-policy"
        outside.write_text("trusted/ci 123\n")
        self.approval.write_text("# no approval\n")
        original_read = Path.read_bytes
        def malicious_read(path):
            if path == self.approval:
                saved = original_read(path)
                path.unlink()
                path.symlink_to(outside)
                data = original_read(path)
                path.unlink()
                path.write_bytes(saved)
                return data
            return original_read(path)
        with patch.object(Path, "read_bytes", malicious_read):
            with self.assertRaises(pub.Denied):
                self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_policy_parent_directory_swap_rejected(self):
        outside = self.root / "external-approved-dir"
        outside.mkdir()
        (outside / "private-ci-approved-repositories.txt").write_text("trusted/ci 123\n")
        self.approval.write_text("# no approval\n")
        original_open = pub.os.open
        replaced = [False]
        def redirect(name, flags, *args, **kwargs):
            if name == ".github" and kwargs.get("dir_fd") is not None and not replaced[0]:
                replaced[0] = True
                (self.root / ".github").rename(self.root / "old-policy-dir")
                (self.root / ".github").symlink_to(outside, target_is_directory=True)
            return original_open(name, flags, *args, **kwargs)
        with patch.object(pub.os, "open", side_effect=redirect):
            with self.assertRaises(pub.Denied):
                self.publish()
        self.assertTrue(replaced[0])
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_hardlinked_approval_policy_rejected(self):
        outside = self.root / "outside-approved-policy"
        outside.write_bytes(self.approval.read_bytes())
        self.approval.unlink()
        self.approval.hardlink_to(outside)
        with self.assertRaisesRegex(pub.Denied, "single-link"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_oversized_approval_policy_rejected(self):
        self.approval.write_text("#" + "x" * (16 * 1024 + 1))
        with self.assertRaisesRegex(pub.Denied, "size limit"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_repeated_failed_reads_do_not_leak_descriptors(self):
        import os
        if not Path("/proc/self/fd").is_dir():
            self.skipTest("requires Linux /proc/self/fd")
        bad = self.source / "nested"
        bad.mkdir()
        (bad / "escape").symlink_to(self.root)
        before = len(os.listdir("/proc/self/fd"))
        for _ in range(200):
            with self.assertRaises(pub.Denied):
                pub.collect_source(self.source, self.root)
        after = len(os.listdir("/proc/self/fd"))
        self.assertLessEqual(after, before + 2)

    def test_concurrent_ancestor_swaps_do_not_expose_external_bytes(self):
        import os
        import threading
        stop = threading.Event()
        root = self.source / "nested"
        moved = self.source / "moved"
        outside = self.root / "outside"
        outside.mkdir()
        (outside / "private.ores").write_text("EXTERNAL SECRET")
        def attacker():
            for _ in range(700):
                if stop.is_set(): break
                try:
                    if root.is_symlink(): root.unlink()
                    if root.is_dir():
                        for item in root.iterdir(): item.unlink()
                        root.rmdir()
                    root.mkdir()
                    (root / "safe.ores").write_text("safe")
                    root.rename(moved)
                    root.symlink_to(outside, target_is_directory=True)
                    root.unlink()
                    for item in moved.iterdir(): item.unlink()
                    moved.rmdir()
                except OSError: pass
        before = len(os.listdir("/proc/self/fd")) if Path("/proc/self/fd").is_dir() else None
        worker = threading.Thread(target=attacker, daemon=True)
        worker.start()
        try:
            for _ in range(450):
                try: files = pub.collect_source(self.source, self.root)
                except pub.Denied: continue
                self.assertFalse(any(b"EXTERNAL SECRET" in data for _, data, _ in files))
        finally:
            stop.set()
            worker.join(3)
        self.assertFalse(worker.is_alive())
        if before is not None:
            self.assertLessEqual(len(os.listdir("/proc/self/fd")), before + 2)

    def test_concurrent_policy_symlink_swap_never_grants_approval(self):
        import os
        import threading
        outside = self.root / "outside-policy"
        outside.write_text("trusted/ci 123\n")
        self.approval.write_text("# no approval\n")
        stop = threading.Event()
        def attacker():
            for _ in range(700):
                if stop.is_set(): break
                try:
                    if self.approval.is_file() or self.approval.is_symlink():
                        self.approval.unlink()
                    self.approval.symlink_to(outside)
                    self.approval.unlink()
                    self.approval.write_text("# no approval\n")
                except OSError: pass
        before = len(os.listdir("/proc/self/fd")) if Path("/proc/self/fd").is_dir() else None
        worker = threading.Thread(target=attacker, daemon=True)
        worker.start()
        try:
            for _ in range(450):
                with self.assertRaises(pub.Denied):
                    pub.checked_policy_fingerprint(self.root, "trusted/ci")
        finally:
            stop.set()
            worker.join(3)
        self.assertFalse(worker.is_alive())
        if before is not None:
            self.assertLessEqual(len(os.listdir("/proc/self/fd")), before + 2)

    def test_invalid_api_sha_rejects_without_commit(self):
        original = self.fake_api
        def bad(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/blobs":
                return {"sha": "not a sha"}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=bad):
            with self.assertRaises(pub.Denied):
                pub.publish("trusted/ci", self.source, TEST_BRANCH, self.root, self.expected_tree, D)
        self.assertFalse(any(r.endswith("/git/refs") for _, r, _ in self.route_calls))

    def test_valid_looking_but_incorrect_blob_sha_is_rejected(self):
        original = self.fake_api
        def wrong(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/blobs":
                return {"sha": C}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=wrong):
            with self.assertRaisesRegex(pub.Denied, "digest"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH, self.root, self.expected_tree, D)
        self.assertFalse(any(r.endswith("/git/refs") for _, r, _ in self.route_calls))

    def test_source_must_be_under_trusted_checkout(self):
        outside = self.root.parent / ("unsafe-" + self.root.name)
        outside.mkdir()
        try:
            (outside / "outside.ores").write_text("private data")
            with patch.object(pub, "gh_api", side_effect=self.fake_api):
                with self.assertRaisesRegex(pub.Denied, "trusted checkout"):
                    pub.publish("trusted/ci", outside, TEST_BRANCH, self.root, self.expected_tree, D)
        finally:
            (outside / "outside.ores").unlink()
            outside.rmdir()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_denied_preflight_halts_before_private_read_or_write(self):
        with patch.object(pub, "require_preflight", side_effect=pub.Denied("not approved")):
            with patch.object(pub, "collect_source",
                              side_effect=AssertionError("source read before approval")):
                with self.assertRaisesRegex(pub.Denied, "not approved"):
                    self.publish()
        # Protected source-main metadata reads precede data-only preflight.
        self.assertTrue(self.route_calls)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_oversized_source_file_rejected(self):
        (self.source / "large").write_bytes(b"x" * (pub.MAX_SINGLE + 1))
        with self.assertRaises(pub.Denied):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_undecodable_source_name_denied_before_git_writes(self):
        import os
        if os.name != "posix":
            self.skipTest("requires POSIX raw-byte file names")
        encoded_dir = os.fsencode(self.source)
        bad_file = os.path.join(encoded_dir, b"bad-\xff.ores")
        fd = os.open(bad_file, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        os.close(fd)
        with self.assertRaisesRegex(pub.Denied, "non-UTF-8 name"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_git_metadata_directory_rejected(self):
        (self.source / ".git").mkdir()
        with self.assertRaises(pub.Denied):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))


    def test_branch_rules_reject_unbound_or_mutable_required_checks(self):
        valid = {
            "enforce_admins": {"enabled": True},
            "required_status_checks": {
                "strict": True, "contexts": ["ci"],
                "checks": [{"context": "ci", "app_id": 15368}]},
            "allow_force_pushes": {"enabled": False},
            "allow_deletions": {"enabled": False},
        }
        self.assertEqual(pub.require_hardened_branch_rules(valid, "test"),
                         (("ci", 15368),))
        for mutation in (
            {"checks": [{"context": "ci", "app_id": None}]},
            {"checks": [{"context": "other", "app_id": 15368}]},
        ):
            broken = json.loads(json.dumps(valid))
            broken["required_status_checks"].update(mutation)
            with self.assertRaises(pub.Denied):
                pub.require_hardened_branch_rules(broken, "test")
        for key in ("allow_force_pushes", "allow_deletions"):
            broken = json.loads(json.dumps(valid))
            broken[key]["enabled"] = True
            with self.assertRaises(pub.Denied):
                pub.require_hardened_branch_rules(broken, "test")

    def test_reviewed_snapshot_binds_exact_carrier_main_commit(self):
        self.set_reviewed_snapshot(carrier_commit=E)
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "carrier main changed"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_reviewed_snapshot_binds_exact_carrier_root_tree(self):
        self.set_reviewed_snapshot(carrier_tree=E)
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "carrier main tree"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))


    def test_carrier_source_ruleset_rejects_bypass_or_weak_rules(self):
        valid = {
            "id": 777, "target": "branch", "source_type": "Repository",
            "source": "trusted/ci", "enforcement": "active",
            "bypass_actors": [],
            "conditions": {"ref_name": {
                "include": [
                    "refs/heads/ci/authorized-*",
                    "refs/heads/ci/oreslang-*",
                ], "exclude": []}},
            "rules": [
                {"type": "update",
                 "parameters": {"update_allows_fetch_and_merge": False}},
                {"type": "deletion"},
            ],
        }
        failures = []
        bad = json.loads(json.dumps(valid))
        bad["bypass_actors"] = [{"actor_type": "RepositoryRole", "actor_id": 5}]
        failures.append(bad)
        bad = json.loads(json.dumps(valid))
        bad["conditions"]["ref_name"]["include"] = ["~ALL"]
        failures.append(bad)
        bad = json.loads(json.dumps(valid))
        bad["rules"] = [bad["rules"][0]]
        failures.append(bad)
        bad = json.loads(json.dumps(valid))
        bad["rules"][0]["parameters"]["update_allows_fetch_and_merge"] = True
        failures.append(bad)
        bad = json.loads(json.dumps(valid))
        bad["rules"].append({"type": "creation"})
        failures.append(bad)

        for response in failures:
            with self.subTest(response=response):
                with patch.object(pub, "gh_api", return_value=response):
                    with self.assertRaises(pub.Denied):
                        pub.require_carrier_source_ruleset("trusted/ci", 777)

    def test_carrier_source_ruleset_exact_contract_accepts(self):
        with patch.object(pub, "gh_api", side_effect=self.fake_api):
            self.assertEqual(pub.require_carrier_source_ruleset("trusted/ci", 777), 777)

    def test_effective_carrier_rules_require_exact_reviewed_ruleset(self):
        valid = [
            {"type": "update", "ruleset_id": 777,
             "ruleset_source_type": "Repository",
             "ruleset_source": "trusted/ci",
             "parameters": {"update_allows_fetch_and_merge": False}},
            {"type": "deletion", "ruleset_id": 777,
             "ruleset_source_type": "Repository",
             "ruleset_source": "trusted/ci"},
        ]
        with patch.object(pub, "gh_api", return_value=valid) as api:
            self.assertEqual(
                pub.require_effective_carrier_source_rules(
                    "trusted/ci", TEST_BRANCH, 777), 777)
            api.assert_called_once_with(
                "repos/trusted/ci/rules/branches/"
                + TEST_BRANCH.replace("/", "%2F") + "?per_page=100&page=1")

        with patch.object(pub, "gh_api", return_value=valid) as api:
            self.assertEqual(
                pub.require_effective_carrier_source_rules(
                    "trusted/ci", AUTH_BRANCH, 777), 777)
            api.assert_called_once_with(
                "repos/trusted/ci/rules/branches/"
                + AUTH_BRANCH.replace("/", "%2F") + "?per_page=100&page=1")

        failures = []
        failures.append(valid[:1])
        wrong_id = json.loads(json.dumps(valid))
        wrong_id[0]["ruleset_id"] = 778
        failures.append(wrong_id)
        wrong_source = json.loads(json.dumps(valid))
        wrong_source[1]["ruleset_source"] = "other/ci"
        failures.append(wrong_source)
        mutable = json.loads(json.dumps(valid))
        mutable[0]["parameters"]["update_allows_fetch_and_merge"] = True
        failures.append(mutable)
        duplicate = json.loads(json.dumps(valid))
        duplicate.append(json.loads(json.dumps(valid[1])))
        failures.append(duplicate)
        creation_conflict = json.loads(json.dumps(valid))
        creation_conflict.append({
            "type": "creation", "ruleset_id": 888,
            "ruleset_source_type": "Repository",
            "ruleset_source": "trusted/ci",
        })
        failures.append(creation_conflict)
        for unsupported in (
                "required_signatures", "pull_request",
                "branch_name_pattern", "commit_message_pattern",
                "required_status_checks", "required_deployments"):
            conflicting = json.loads(json.dumps(valid))
            conflicting.append({
                "type": unsupported, "ruleset_id": 888,
                "ruleset_source_type": "Repository",
                "ruleset_source": "trusted/ci",
            })
            failures.append(conflicting)
        for response in failures:
            with self.subTest(response=response):
                with patch.object(pub, "gh_api", return_value=response):
                    with self.assertRaises(pub.Denied):
                        pub.require_effective_carrier_source_rules(
                            "trusted/ci", TEST_BRANCH, 777)

    def test_effective_rules_page_99_passes_and_full_100_denied(self):
        baseline = [
            {"type": "update", "ruleset_id": 777,
             "ruleset_source_type": "Repository",
             "ruleset_source": "trusted/ci",
             "parameters": {"update_allows_fetch_and_merge": False}},
            {"type": "deletion", "ruleset_id": 777,
             "ruleset_source_type": "Repository",
             "ruleset_source": "trusted/ci"}]
        filler = [{"type": "required_linear_history"} for _ in range(97)]
        with patch.object(pub, "gh_api", return_value=baseline + filler):
            self.assertEqual(pub.require_effective_carrier_source_rules(
                "trusted/ci", TEST_BRANCH, 777), 777)
        with patch.object(pub, "gh_api", return_value=baseline + filler +
                          [{"type": "required_linear_history"}]):
            with self.assertRaisesRegex(pub.Denied, "incomplete"):
                pub.require_effective_carrier_source_rules(
                    "trusted/ci", TEST_BRANCH, 777)

    def test_effective_rules_30_and_31_entries_are_complete(self):
        baseline = [
            {"type": "update", "ruleset_id": 777,
             "ruleset_source_type": "Repository",
             "ruleset_source": "trusted/ci",
             "parameters": {"update_allows_fetch_and_merge": False}},
            {"type": "deletion", "ruleset_id": 777,
             "ruleset_source_type": "Repository",
             "ruleset_source": "trusted/ci"}]
        for count in (30, 31):
            rules = baseline + [{"type": "required_linear_history"}] * (count - 2)
            with self.subTest(count=count):
                with patch.object(pub, "gh_api", return_value=rules) as api:
                    self.assertEqual(pub.require_effective_carrier_source_rules(
                        "trusted/ci", TEST_BRANCH, 777), 777)
                    api.assert_called_once_with(
                        "repos/trusted/ci/rules/branches/"
                        + TEST_BRANCH.replace("/", "%2F") + "?per_page=100&page=1")

    def test_effective_rules_strict_paginated_api_array_route(self):
        exact = ("repos/trusted/ci/rules/branches/"
                 + TEST_BRANCH.replace("/", "%2F") + "?per_page=100&page=1")
        near_miss = ("repos/trusted/ci/rules/branches/"
                     + TEST_BRANCH.replace("/", "%2F") + "?per_page=30&page=1")
        def fake_run(argv, **kwargs):
            return subprocess.CompletedProcess(argv, 0, stdout="[]", stderr="")
        with patch.object(pub.subprocess, "run", side_effect=fake_run):
            self.assertEqual(pub.gh_api(exact), [])
            with self.assertRaisesRegex(pub.Denied, "unexpected GitHub response shape"):
                pub.gh_api(near_miss)

    def test_effective_carrier_rules_rechecked_before_every_write(self):
        original = self.fake_api
        calls = {"effective": 0}
        effective_route = (
            "repos/trusted/ci/rules/branches/"
            + TEST_BRANCH.replace("/", "%2F") + "?per_page=100&page=1")

        def revoke_effective_rule(route, method="GET", payload=None):
            if route == effective_route:
                calls["effective"] += 1
                if calls["effective"] >= 2:
                    self.route_calls.append((method, route, payload))
                    return [
                        {"type": "deletion", "ruleset_id": 777,
                         "ruleset_source_type": "Repository",
                         "ruleset_source": "trusted/ci"},
                    ]
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=revoke_effective_rule):
            with self.assertRaisesRegex(pub.Denied, "not effective"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_gh_api_accepts_only_exact_matching_ref_array_route(self):
        exact = (
            "repos/trusted/ci/git/matching-refs/heads/"
            + TEST_BRANCH + "?per_page=1&page=1")
        near_miss = (
            "repos/trusted/ci/git/matching-refs/heads/"
            + TEST_BRANCH + "?per_page=2&page=1")

        def fake_run(argv, **kwargs):
            return subprocess.CompletedProcess(argv, 0, stdout="[]", stderr="")

        with patch.object(pub.subprocess, "run", side_effect=fake_run):
            self.assertEqual(pub.gh_api(exact), [])
            with self.assertRaisesRegex(pub.Denied, "unexpected GitHub response shape"):
                pub.gh_api(near_miss)

    def test_api_json_accepts_explicit_top_level_rule_array(self):
        raw = (
            '[{"type":"update","ruleset_id":777},'
            '{"type":"deletion","ruleset_id":777}]')
        self.assertEqual(
            pub.strict_github_api_json(raw, root_type=list)[0]["type"],
            "update")
        with self.assertRaises(pub.Denied):
            pub.strict_github_api_json(raw)

    def test_snapshot_branch_must_encode_source_and_carrier_main(self):
        with self.assertRaisesRegex(pub.Denied, "source and carrier-main SHAs"):
            self.publish(branch="ci/oreslang-" + D + "-" + E)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

        self.route_calls.clear()
        with patch.object(pub, "checked_policy_fingerprint",
                          side_effect=AssertionError("policy read too early")):
            with self.assertRaisesRegex(pub.Denied, "full approved source commit SHA"):
                self.publish(branch="ci/oreslang-" + E + "-" + A)
        self.assertEqual(self.route_calls, [])

    def test_effective_creation_rule_denies_before_source_read(self):
        original = self.fake_api
        effective_route = (
            "repos/trusted/ci/rules/branches/"
            + TEST_BRANCH.replace("/", "%2F") + "?per_page=100&page=1")

        def block_creation(route, method="GET", payload=None):
            response = original(route, method, payload)
            if route == effective_route:
                response = json.loads(json.dumps(response))
                response.append({
                    "type": "creation", "ruleset_id": 888,
                    "ruleset_source_type": "Repository",
                    "ruleset_source": "trusted/ci",
                })
            return response

        with patch.object(pub, "gh_api", side_effect=block_creation):
            with patch.object(pub, "collect_source",
                              side_effect=AssertionError("private source read too early")):
                with self.assertRaisesRegex(pub.Denied, "unsupported branch rules"):
                    pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_unaudited_effective_rule_denies_before_source_read(self):
        original = self.fake_api
        effective_route = (
            "repos/trusted/ci/rules/branches/"
            + TEST_BRANCH.replace("/", "%2F") + "?per_page=100&page=1")

        def add_signature_requirement(route, method="GET", payload=None):
            response = original(route, method, payload)
            if route == effective_route:
                response = json.loads(json.dumps(response))
                response.append({
                    "type": "required_signatures", "ruleset_id": 888,
                    "ruleset_source_type": "Repository",
                    "ruleset_source": "trusted/ci",
                })
            return response

        with patch.object(pub, "gh_api", side_effect=add_signature_requirement):
            with patch.object(pub, "collect_source",
                              side_effect=AssertionError("private source read too early")):
                with self.assertRaisesRegex(pub.Denied, "unsupported branch rules"):
                    pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_existing_source_ref_denies_before_source_read(self):
        original = self.fake_api
        matching_route = (
            "repos/trusted/ci/git/matching-refs/heads/"
            + TEST_BRANCH + "?per_page=1&page=1")

        def existing_ref(route, method="GET", payload=None):
            if route == matching_route:
                self.route_calls.append((method, route, payload))
                return [{
                    "ref": "refs/heads/" + TEST_BRANCH,
                    "object": {"sha": C, "type": "commit"},
                }]
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=existing_ref):
            with patch.object(pub, "collect_source",
                              side_effect=AssertionError("private source read too early")):
                with self.assertRaisesRegex(pub.Denied, "source ref already exists"):
                    pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_source_approval_missing_denies_before_source_read(self):
        self.carrier_reviewed_snapshot = "# no approvals\n"
        raw = self.carrier_reviewed_snapshot.encode("utf-8")
        self.carrier_snapshot_sha = hashlib.sha1(
            b"blob " + str(len(raw)).encode("ascii") + b"\0" + raw
        ).hexdigest()
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "has not independently approved"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_source_approval_wrong_tree_denies_before_source_read(self):
        self.set_carrier_reviewed_snapshot(tree=E)
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "has not independently approved"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_source_ledger_requires_terminal_codeowner_rule(self):
        self.carrier_codeowners_text = (
            "/.github/CODEOWNERS @ORESoftware\n"
            "/.github/workflows/ @ORESoftware\n"
        )
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "CODEOWNER coverage"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_publisher_policy_required_before_source_read(self):
        valid = self.carrier_publisher_policy_text
        for policy in (
                "",
                A + " " + B + "\n",
                B + " " + A + "\n",
                A + " " + A + "\n" + A + " " + A + "\n",
                "not-a-policy-row\n"):
            with self.subTest(policy=policy):
                self.carrier_publisher_policy_text = policy
                with patch.object(pub, "collect_source",
                                  side_effect=AssertionError("private source read too early")):
                    with self.assertRaises(pub.Denied):
                        self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))
                self.route_calls.clear()
        self.carrier_publisher_policy_text = valid

    def test_carrier_publisher_policy_blob_digest_must_match(self):
        self.carrier_publisher_policy_sha = "f" * 40
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "publisher policy integrity failed"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))
        self.carrier_publisher_policy_sha = None

    def test_sealed_build_images_are_required_before_source_read(self):
        valid = self.carrier_build_images_text
        for policy in (
                "",
                "java21 sha256:" + "a" * 64 + "\n",
                "java21 sha256:" + "a" * 64 + "\n"
                "java21 sha256:" + "b" * 64 + "\n"
                "java25 sha256:" + "c" * 64 + "\n",
                "java21 not-a-digest\njava25 sha256:" + "b" * 64 + "\n"):
            with self.subTest(policy=policy):
                self.carrier_build_images_text = policy
                with patch.object(pub, "collect_source",
                                  side_effect=AssertionError("private source read too early")):
                    with self.assertRaises(pub.Denied):
                        self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))
                self.route_calls.clear()
        self.carrier_build_images_text = valid

    def test_carrier_execution_profile_required_before_source_read(self):
        valid = self.carrier_execution_profile_text
        for policy in (
                "",
                "profile unknown\n"
                f"trusted-pom-blob {self.trusted_pom_sha}\n"
                f"workflow .github/workflows/oreslang-private-ci-gate.yml {W1}\n",
                "profile docker-networkless-maven-v1\n"
                "trusted-pom-blob not-a-sha\n"
                f"workflow .github/workflows/oreslang-private-ci-gate.yml {W1}\n",
                "profile docker-networkless-maven-v1\n"
                f"trusted-pom-blob {self.trusted_pom_sha}\n"
                f"workflow .github/workflows/oreslang-private-ci-gate.yml {W2}\n"):
            with self.subTest(policy=policy):
                self.carrier_execution_profile_text = policy
                with patch.object(pub, "collect_source",
                                  side_effect=AssertionError("private source read too early")):
                    with self.assertRaises(pub.Denied):
                        self.publish()
                self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))
                self.route_calls.clear()
        self.carrier_execution_profile_text = valid

    def test_carrier_execution_profile_blob_digest_must_match(self):
        self.carrier_execution_profile_sha = "f" * 40
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "profile integrity failed"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_source_pom_must_match_execution_profile_before_source_read(self):
        original = self.fake_api

        def wrong_pom(route, method="GET", payload=None):
            if route == f"repos/{pub.SOURCE_REPOSITORY}/git/trees/{self.expected_tree}":
                response = original(route, method, payload)
                response["tree"] = [dict(item) for item in response["tree"]]
                for item in response["tree"]:
                    if item.get("path") == "pom.xml":
                        item["sha"] = E
                return response
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=wrong_pom):
            with patch.object(pub, "collect_source",
                              side_effect=AssertionError("private source read too early")):
                with self.assertRaisesRegex(pub.Denied, "pom.xml differs"):
                    pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_execution_profile_revocation_stops_next_write(self):
        original = self.fake_api
        revoked = [False]

        def revoke(route, method="GET", payload=None):
            result = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs" and method == "POST":
                revoked[0] = True
            if (revoked[0] and route == pub.at_ref(
                    "repos/trusted/ci/contents/"
                    + pub.CARRIER_EXECUTION_PROFILE_PATH, A)):
                raw = b"# revoked\n"
                sha = hashlib.sha1(
                    b"blob " + str(len(raw)).encode("ascii")
                    + bytes([0]) + raw
                ).hexdigest()
                return {"type": "file", "encoding": "base64", "size": len(raw),
                        "sha": sha,
                        "content": base64.b64encode(raw).decode("ascii")}
            return result

        with patch.object(pub, "gh_api", side_effect=revoke):
            with self.assertRaises(pub.Denied):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        writes = [route for method, route, _ in self.route_calls if method == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])

    def test_carrier_source_approval_revocation_stops_after_first_blob(self):
        original = self.fake_api
        def revoke(route, method="GET", payload=None):
            response = original(route, method, payload)
            if route == "repos/trusted/ci/git/blobs" and method == "POST":
                self.set_carrier_reviewed_snapshot(tree=E)
            return response
        with patch.object(pub, "gh_api", side_effect=revoke):
            with self.assertRaises(pub.Denied):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        writes = [route for method, route, _ in self.route_calls if method == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])


    def test_source_authorization_reads_are_bound_to_reviewed_main_commit(self):
        self.publish()
        sensitive = {
            pub.at_ref(pub.PROTECTED_POLICY_ROUTE, A),
            pub.at_ref(pub.REVIEWED_SNAPSHOTS_ROUTE, A),
            pub.at_ref(pub.CODEOWNERS_ROUTE, A),
            pub.at_ref(pub.CODEOWNERS_ERRORS_ROUTE, A),
        }
        requested = {route for method, route, _ in self.route_calls
                     if method == "GET" and route in sensitive}
        self.assertEqual(requested, sensitive)
        self.assertFalse(any(
            route.endswith("?ref=main")
            for method, route, _ in self.route_calls
            if method == "GET" and route.startswith(pub.SOURCE_METADATA_ROUTE + "/")))

    def test_floating_source_snapshot_cannot_authorize_pinned_main(self):
        original = self.fake_api
        empty = b"# no source snapshots at reviewed commit\n"
        empty_sha = hashlib.sha1(
            b"blob " + str(len(empty)).encode("ascii") + b"\\0" + empty
        ).hexdigest()

        def split_source_main(route, method="GET", payload=None):
            if route == pub.at_ref(pub.REVIEWED_SNAPSHOTS_ROUTE, A):
                self.route_calls.append((method, route, payload))
                return {"type": "file", "encoding": "base64",
                        "size": len(empty), "sha": empty_sha,
                        "content": base64.b64encode(empty).decode("ascii")}
            if route == pub.REVIEWED_SNAPSHOTS_ROUTE + "?ref=main":
                raise AssertionError("floating source main must never be consulted")
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=split_source_main):
            with patch.object(pub, "collect_source",
                              side_effect=AssertionError("private source read too early")):
                with self.assertRaisesRegex(
                        pub.Denied, "immutable source snapshot is not independently approved"):
                    pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_authorization_reads_are_bound_to_pinned_main_commit(self):
        self.publish()
        expected = {
            pub.at_ref("repos/trusted/ci/contents/.github/CODEOWNERS", A),
            pub.at_ref("repos/trusted/ci/codeowners/errors", A),
            pub.at_ref("repos/trusted/ci/contents/" + pub.CARRIER_APPROVAL_PATH, A),
        }
        requested = {route for method, route, _ in self.route_calls
                     if method == "GET" and route in expected}
        self.assertEqual(requested, expected)
        self.assertFalse(any(
            route.endswith("?ref=main")
            for method, route, _ in self.route_calls
            if method == "GET" and route.startswith("repos/trusted/ci/")))

    def test_floating_carrier_ledger_cannot_authorize_pinned_main(self):
        original = self.fake_api
        empty = b"# no carrier source approvals at reviewed commit\n"
        empty_sha = hashlib.sha1(
            b"blob " + str(len(empty)).encode("ascii") + b"\\0" + empty
        ).hexdigest()
        pinned = pub.at_ref(
            "repos/trusted/ci/contents/" + pub.CARRIER_APPROVAL_PATH, A)

        def split_carrier_main(route, method="GET", payload=None):
            if route == pinned:
                self.route_calls.append((method, route, payload))
                return {"type": "file", "encoding": "base64",
                        "size": len(empty), "sha": empty_sha,
                        "content": base64.b64encode(empty).decode("ascii")}
            if route == ("repos/trusted/ci/contents/" + pub.CARRIER_APPROVAL_PATH
                         + "?ref=main"):
                raise AssertionError("floating carrier main must never be consulted")
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=split_carrier_main):
            with patch.object(pub, "collect_source",
                              side_effect=AssertionError("private source read too early")):
                with self.assertRaisesRegex(
                        pub.Denied, "has not independently approved"):
                    pub.publish("trusted/ci", self.source, TEST_BRANCH,
                                self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))


    def test_api_json_rejects_duplicate_repository_id(self):
        with self.assertRaisesRegex(pub.Denied, "duplicate"):
            pub.strict_github_api_json('{"id":123,"id":999}')

    def test_api_json_rejects_nested_duplicate_owner_id(self):
        with self.assertRaisesRegex(pub.Denied, "duplicate"):
            pub.strict_github_api_json('{"owner":{"id":123,"id":999}}')

    def test_api_json_rejects_unicode_escaped_duplicate_key(self):
        with self.assertRaisesRegex(pub.Denied, "duplicate"):
            pub.strict_github_api_json('{"id":123,"\\u0069d":999}')

    def test_api_json_rejects_nonstandard_numeric_values(self):
        for constant in ("NaN", "Infinity", "-Infinity"):
            with self.subTest(constant=constant):
                with self.assertRaisesRegex(pub.Denied, "nonstandard"):
                    pub.strict_github_api_json('{"id":' + constant + '}')

    def test_api_json_rejects_oversized_response(self):
        with self.assertRaisesRegex(pub.Denied, "oversized"):
            pub.strict_github_api_json('{"value":"' + "x" * (2 * 1024 * 1024) + '"}')

    def test_api_json_rejects_malformed_and_non_object(self):
        for value in ("{", "[1]", "null", "true", "123"):
            with self.subTest(value=value):
                with self.assertRaises(pub.Denied):
                    pub.strict_github_api_json(value)

    def test_api_json_accepts_normal_nested_repository_response(self):
        self.assertEqual(pub.strict_github_api_json(
            '{"id":123,"owner":{"id":456},"private":true}'),
            {"id":123,"owner":{"id":456},"private":True})

    def test_gh_api_rejects_ambiguous_metadata_before_repo_identity_check(self):
        response = type("Response", (), {
            "returncode": 0,
            "stdout": '{"full_name":"trusted/ci","id":123,"id":999}',
            "stderr": "",
        })()
        with patch.object(pub.subprocess, "run", return_value=response):
            with self.assertRaisesRegex(pub.Denied, "duplicate"):
                pub.checked_repo("trusted/ci", expected_id=123)



    def test_api_json_rejects_integer_conversion_exhaustion(self):
        with self.assertRaisesRegex(pub.Denied, "invalid GitHub API JSON"):
            pub.strict_github_api_json('{"id":' + '9' * 5000 + '}')

    def test_api_json_rejects_nonfinite_exponents(self):
        for number in ("1e9999999", "-1e999999", "1e" + "9" * 400):
            with self.subTest(number=number[:30]):
                with self.assertRaises(pub.Denied):
                    pub.strict_github_api_json('{"value":' + number + '}')

    def test_api_json_rejects_excessive_nesting_without_crashing(self):
        with self.assertRaisesRegex(pub.Denied, "invalid GitHub API JSON"):
            pub.strict_github_api_json('{"data":' + '[' * 10000 +
                                       '0' + ']' * 10000 + '}')





    def test_carrier_fork_denied_before_source_read(self):
        self.carrier_is_fork = [True] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "standalone repository"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_missing_action_sha_pinning_denied_before_source_read(self):
        self.carrier_sha_pinning_required = [False] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "immutable Action SHA pins"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_all_actions_denied_before_source_read(self):
        self.carrier_allowed_actions = ["all"] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "must not allow all third-party Actions"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_write_token_denied_before_source_read(self):
        self.carrier_workflow_permissions = ["write"] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "GITHUB_TOKEN permissions are too broad"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_pr_approval_token_denied_before_source_read(self):
        self.carrier_can_approve_pr_reviews = [True] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "GITHUB_TOKEN permissions are too broad"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_long_retention_denied_before_source_read(self):
        self.carrier_retention_days = [30] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "retention exceeds security limit"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_private_forking_denied_before_source_read(self):
        self.carrier_allow_forking = [True] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "disable private repository forking"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_actions_posture_change_denies_before_first_write(self):
        # Initial admission passes; the first per-write recheck observes drift.
        self.carrier_retention_days = [7, 30] + [30] * 98
        with self.assertRaisesRegex(pub.Denied, "retention exceeds security limit"):
            self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_selected_actions_must_be_github_owned_only(self):
        self.carrier_verified_actions = [True] * 100
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "selected Actions policy is too broad"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))


    def test_unlisted_carrier_workflow_denies_before_source_read(self):
        self.carrier_extra_workflow = ".github/workflows/unreviewed.yml"
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "workflow surface differs"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_truncated_carrier_tree_denies_before_source_read(self):
        self.carrier_tree_truncated = True
        with patch.object(pub, "collect_source",
                          side_effect=AssertionError("private source read too early")):
            with self.assertRaisesRegex(pub.Denied, "recursive tree is unavailable or truncated"):
                self.publish()
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_carrier_workflow_manifest_drift_denies_before_first_write(self):
        original = self.fake_api
        calls = {"manifest": 0}
        manifest_route = pub.at_ref(
            "repos/trusted/ci/contents/" + pub.CARRIER_WORKFLOW_MANIFEST_PATH, A)

        def drift(route, method="GET", payload=None):
            if route == manifest_route:
                calls["manifest"] += 1
                if calls["manifest"] >= 2:
                    self.route_calls.append((method, route, payload))
                    raw = (
                        ".github/workflows/oreslang-private-ci-gate.yml " + W1 + "\n"
                    ).encode("utf-8")
                    sha = hashlib.sha1(
                        b"blob " + str(len(raw)).encode("ascii") + bytes([0]) + raw
                    ).hexdigest()
                    return {"type": "file", "encoding": "base64", "size": len(raw),
                            "sha": sha,
                            "content": base64.b64encode(raw).decode("ascii")}
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=drift):
            with self.assertRaisesRegex(pub.Denied, "workflow manifest changed"):
                pub.publish("trusted/ci", self.source, TEST_BRANCH,
                            self.root, self.expected_tree, D)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))


    def test_main_direct_invocation_requires_independent_bootstrap(self):
        argv = [
            "trusted/ci", "--source-dir", str(self.source),
            "--branch", TEST_BRANCH,
            "--expected-source-tree", self.expected_tree,
            "--expected-source-commit", D,
        ]
        old_root = pub.__dict__.pop("_ORESLANG_VERIFIED_SOURCE_ROOT", None)
        old_blob = pub.__dict__.pop("_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA", None)
        try:
            with patch.object(
                    pub, "publish",
                    side_effect=AssertionError("direct invocation must not publish")) as publish:
                self.assertEqual(pub.main(argv), 1)
                publish.assert_not_called()
        finally:
            if old_root is not None:
                pub.__dict__["_ORESLANG_VERIFIED_SOURCE_ROOT"] = old_root
            if old_blob is not None:
                pub.__dict__["_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA"] = old_blob

    def test_main_accepts_only_bootstrap_attested_execution_context(self):
        argv = [
            "trusted/ci", "--source-dir", str(self.source),
            "--branch", TEST_BRANCH,
            "--expected-source-tree", self.expected_tree,
            "--expected-source-commit", D,
        ]
        sentinel = object()
        old_root = pub.__dict__.get("_ORESLANG_VERIFIED_SOURCE_ROOT", sentinel)
        old_blob = pub.__dict__.get("_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA", sentinel)
        pub.__dict__["_ORESLANG_VERIFIED_SOURCE_ROOT"] = str(self.root)
        pub.__dict__["_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA"] = "f" * 40
        try:
            with patch.object(pub, "publish", return_value=(A, 1)) as publish:
                self.assertEqual(pub.main(argv), 0)
                self.assertTrue(publish.called)
                self.assertEqual(publish.call_args.args[3], self.root.resolve())
        finally:
            if old_root is sentinel:
                pub.__dict__.pop("_ORESLANG_VERIFIED_SOURCE_ROOT", None)
            else:
                pub.__dict__["_ORESLANG_VERIFIED_SOURCE_ROOT"] = old_root
            if old_blob is sentinel:
                pub.__dict__.pop("_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA", None)
            else:
                pub.__dict__["_ORESLANG_VERIFIED_PUBLISHER_BLOB_SHA"] = old_blob


if __name__ == "__main__":
    unittest.main(verbosity=2)
