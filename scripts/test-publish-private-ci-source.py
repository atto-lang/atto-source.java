#!/usr/bin/env python3
"""Offline adversarial tests for the private destination-bound publisher."""
import importlib.util
import base64
import hashlib
import re
import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

MODULE = Path(__file__).with_name("publish-private-ci-source.py")
spec = importlib.util.spec_from_file_location("private_publisher", MODULE)
pub = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pub)
ORIGINAL_VERIFY_PROTECTED_ORIGIN = pub.verify_protected_origin
ORIGINAL_VERIFY_EXACT_SOURCE_TREE = pub.verified_exact_source_tree
ORIGINAL_REQUIRE_PREFLIGHT = pub.require_preflight
ORIGINAL_REQUIRE_RESOLVED = pub.require_resolved_blocking_incidents
A, B, C, D, E = ("a"*40, "b"*40, "c"*40, "d"*40, "e"*40)


class DestinationBoundPublisherTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.source = self.root / "source"
        self.source.mkdir()
        (self.root / ".github").mkdir()
        self.approval = self.root / ".github" / "private-ci-approved-repositories.txt"
        self.approval.write_text("trusted/ci 246810\n")
        (self.source / "hello.ores").write_text("pub fnc main(): int { return 42; }\n")
        self.protected_policy = b"trusted/ci\n"
        self.main_protected = True
        self.main_sha = A
        self.protection_rules = {
            "required_pull_request_reviews": {
                "require_code_owner_reviews": True,
                "dismiss_stale_reviews": True,
                "required_approving_review_count": 1},
            "required_status_checks": {"strict": True,
                                       "contexts": ["preflight-regressions"],
                                       "checks": [{"context": "preflight-regressions",
                                                   "app_id": pub.REQUIRED_PRIVATE_CI_APP_ID}]},
            "enforce_admins": {"enabled": True},
            "allow_force_pushes": {"enabled": False},
            "allow_deletions": {"enabled": False}}
        self.route_calls = []
        self.visibility = ["private"] * 200
        self.destination_ids = [123456789] * 200
        self.source_ids = [pub.SOURCE_REPOSITORY_ID] * 200
        # Unit-test-only identity. The production pinned destination list is
        # unchanged and cannot authorize this synthetic trusted/ci carrier.
        pinned = patch.dict(pub.PINNED_DESTINATION_IDS, {"trusted/ci": 123456789})
        pinned.start()
        self.addCleanup(pinned.stop)
        self.real_preflight = pub.require_preflight
        self.preflight = patch.object(pub, "require_preflight")
        self.preflight.start()
        self.addCleanup(self.preflight.stop)
        # Other publisher tests exercise the downstream write path. The real
        # incident API predicate is tested separately with identity fixtures.
        self.incident_guard = patch.object(pub, "require_resolved_blocking_incidents")
        self.incident_mock = self.incident_guard.start()
        self.addCleanup(self.incident_guard.stop)
        # Existing isolated transfer/FS tests model the downstream publisher;
        # protected-source provenance gets independent real-guard tests below.
        self.origin_guard = patch.object(pub, "verify_protected_origin")
        self.origin_guard.start()
        self.addCleanup(self.origin_guard.stop)
        # Existing transfer/FS tests verify post-attestation behavior; the
        # source Git-tree verifier is tested separately against mocked origin.
        self.source_tree_guard = patch.object(
            pub, "verified_exact_source_tree", return_value=D)
        self.source_tree_mock = self.source_tree_guard.start()
        self.addCleanup(self.source_tree_guard.stop)

    def incident_api(self, states=None, repository_id=None, issue_ids=None):
        states = states or {
            22: ("closed", "completed"),
            77: ("closed", "completed"),
            127: ("closed", "completed"),
            171: ("closed", "completed"),
            172: ("closed", "completed"),
        }
        repository_id = (
            pub.BLOCKING_INCIDENT_REPOSITORY_ID
            if repository_id is None else repository_id
        )
        issue_ids = dict(pub.BLOCKING_INCIDENT_IDS if issue_ids is None else issue_ids)
        def api(route, method="GET", payload=None):
            if route == "repos/" + pub.BLOCKING_INCIDENT_REPO:
                return {
                    "id": repository_id,
                    "full_name": pub.BLOCKING_INCIDENT_REPO,
                    "private": True,
                    "visibility": "private",
                    "archived": False,
                    "disabled": False,
                    "fork": False,
                }
            prefix = "repos/" + pub.BLOCKING_INCIDENT_REPO + "/issues/"
            if route.startswith(prefix):
                number = int(route[len(prefix):])
                state, reason = states[number]
                repository_url = (
                    "https://api.github.com/repos/"
                    + pub.BLOCKING_INCIDENT_REPO
                )
                return {
                    "id": issue_ids[number],
                    "number": number,
                    "repository_url": repository_url,
                    "url": repository_url + "/issues/" + str(number),
                    "html_url": (
                        "https://github.com/"
                        + pub.BLOCKING_INCIDENT_REPO
                        + "/issues/"
                        + str(number)
                    ),
                    "state": state,
                    "state_reason": reason,
                }
            raise AssertionError((method, route))
        return api

    def test_blocking_p0_incidents_accept_only_completed_closure(self):
        with patch.object(pub, "gh_api", side_effect=self.incident_api()):
            ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_open_issue(self):
        states = {
            22: ("closed", "completed"),
            77: ("open", None),
        }
        with patch.object(pub, "gh_api", side_effect=self.incident_api(states)):
            with self.assertRaisesRegex(pub.Denied, "#77 remains unresolved"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_open_issue_127(self):
        states = {
            22: ("closed", "completed"),
            77: ("closed", "completed"),
            127: ("open", None),
        }
        with patch.object(pub, "gh_api", side_effect=self.incident_api(states)):
            with self.assertRaisesRegex(pub.Denied, "#127 remains unresolved"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_not_planned_closure(self):
        states = {
            22: ("closed", "not_planned"),
            77: ("closed", "completed"),
        }
        with patch.object(pub, "gh_api", side_effect=self.incident_api(states)):
            with self.assertRaisesRegex(pub.Denied, "#22 remains unresolved"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_issue_identity_drift(self):
        ids = dict(pub.BLOCKING_INCIDENT_IDS)
        ids[22] += 1
        with patch.object(
            pub, "gh_api",
            side_effect=self.incident_api(issue_ids=ids),
        ):
            with self.assertRaisesRegex(pub.Denied, "incident identity"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_issue_127_identity_drift(self):
        ids = dict(pub.BLOCKING_INCIDENT_IDS)
        ids[127] += 1
        with patch.object(
            pub, "gh_api",
            side_effect=self.incident_api(issue_ids=ids),
        ):
            with self.assertRaisesRegex(pub.Denied, "incident identity"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_repository_identity_drift(self):
        with patch.object(
            pub, "gh_api",
            side_effect=self.incident_api(
                repository_id=pub.BLOCKING_INCIDENT_REPOSITORY_ID + 1
            ),
        ):
            with self.assertRaisesRegex(pub.Denied, "repository identity/state"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_quarantined_incident_carrier_rejected_before_incident_or_local_guard(self):
        with (
            patch.object(pub, "require_resolved_blocking_incidents") as incidents,
            patch.object(pub.subprocess, "run") as run,
            patch.object(pub, "gh_api") as api,
        ):
            with self.assertRaisesRegex(pub.Denied, "quarantined"):
                ORIGINAL_REQUIRE_PREFLIGHT("zed-pkg-test/java-app", self.root)
            incidents.assert_not_called()
            run.assert_not_called()
            api.assert_not_called()

    def test_blocking_p0_incidents_reject_open_issue_171(self):
        states = {
            22: ("closed", "completed"),
            77: ("closed", "completed"),
            127: ("closed", "completed"),
            171: ("open", None),
        }
        with patch.object(pub, "gh_api", side_effect=self.incident_api(states)):
            with self.assertRaisesRegex(pub.Denied, "#171 remains unresolved"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_issue_171_identity_drift(self):
        ids = dict(pub.BLOCKING_INCIDENT_IDS)
        ids[171] += 1
        with patch.object(
            pub, "gh_api", side_effect=self.incident_api(issue_ids=ids),
        ):
            with self.assertRaisesRegex(pub.Denied, "incident identity"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_issue_171_not_planned(self):
        states = {
            22: ("closed", "completed"),
            77: ("closed", "completed"),
            127: ("closed", "completed"),
            171: ("closed", "not_planned"),
        }
        with patch.object(pub, "gh_api", side_effect=self.incident_api(states)):
            with self.assertRaisesRegex(pub.Denied, "#171 remains unresolved"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_open_issue_172(self):
        states = {
            22: ("closed", "completed"),
            77: ("closed", "completed"),
            127: ("closed", "completed"),
            171: ("closed", "completed"),
            172: ("open", None),
        }
        with patch.object(pub, "gh_api", side_effect=self.incident_api(states)):
            with self.assertRaisesRegex(pub.Denied, "#172 remains unresolved"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_issue_172_identity_drift(self):
        ids = dict(pub.BLOCKING_INCIDENT_IDS)
        ids[172] += 1
        with patch.object(
            pub, "gh_api", side_effect=self.incident_api(issue_ids=ids),
        ):
            with self.assertRaisesRegex(pub.Denied, "incident identity"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_blocking_p0_incidents_reject_issue_172_not_planned(self):
        states = {
            22: ("closed", "completed"),
            77: ("closed", "completed"),
            127: ("closed", "completed"),
            171: ("closed", "completed"),
            172: ("closed", "not_planned"),
        }
        with patch.object(pub, "gh_api", side_effect=self.incident_api(states)):
            with self.assertRaisesRegex(pub.Denied, "#172 remains unresolved"):
                ORIGINAL_REQUIRE_RESOLVED()

    def test_quarantined_recovery_carrier_rejected_before_any_source_access(self):
        with (
            patch.object(pub, "require_resolved_blocking_incidents") as incidents,
            patch.object(pub, "checked_policy_approval") as policy,
            patch.object(pub, "checked_repo") as identity,
            patch.object(pub, "collect_source") as collect,
            patch.object(pub, "gh_api") as api,
        ):
            with self.assertRaisesRegex(pub.Denied, "quarantined"):
                ORIGINAL_REQUIRE_PREFLIGHT(
                    "agent-pontifex-test/agent-pontifex-e2e-tests", self.root,
                )
            incidents.assert_not_called()
            policy.assert_not_called()
            identity.assert_not_called()
            collect.assert_not_called()
            api.assert_not_called()

    def test_quarantined_llvm_carrier_rejected_before_any_source_access(self):
        with (
            patch.object(pub, "require_resolved_blocking_incidents") as incidents,
            patch.object(pub, "checked_policy_approval") as policy,
            patch.object(pub, "checked_repo") as identity,
            patch.object(pub, "collect_source") as collect,
            patch.object(pub, "gh_api") as api,
        ):
            with self.assertRaisesRegex(pub.Denied, "quarantined"):
                ORIGINAL_REQUIRE_PREFLIGHT("led-dynamo/leddy-e2e", self.root)
            incidents.assert_not_called()
            policy.assert_not_called()
            identity.assert_not_called()
            collect.assert_not_called()
            api.assert_not_called()

    def test_preflight_checks_blocking_incidents_before_local_guard(self):
        with (
            patch.object(
                pub, "require_resolved_blocking_incidents",
                side_effect=pub.Denied("blocking incident"),
            ),
            patch.object(pub.subprocess, "run") as run,
        ):
            with self.assertRaisesRegex(pub.Denied, "blocking incident"):
                ORIGINAL_REQUIRE_PREFLIGHT("trusted/ci", self.root)
            run.assert_not_called()

    def test_preflight_treats_checkout_guard_as_data_only(self):
        digest = b"x" * 32
        with (
            patch.object(pub, "require_resolved_blocking_incidents") as incidents,
            patch.object(
                pub, "checked_policy_approval",
                return_value=(digest, 246810),
            ) as policy,
            patch.object(pub, "checked_repo", return_value={"id": 246810}) as repo,
            patch.object(pub.subprocess, "run") as run,
        ):
            ORIGINAL_REQUIRE_PREFLIGHT("trusted/ci", self.root)
            incidents.assert_called_once_with()
            policy.assert_called_once_with(self.root, "trusted/ci")
            repo.assert_called_once_with("trusted/ci", 246810)
            run.assert_not_called()

    def test_descriptor_safety_flags_require_distinct_positive_integers(self):
        with (
            patch.object(pub.os, "O_DIRECTORY", 1, create=True),
            patch.object(pub.os, "O_NOFOLLOW", 2, create=True),
            patch.object(pub.os, "O_NONBLOCK", 4, create=True),
        ):
            self.assertTrue(pub.safe_descriptor_flags_available())

        invalid = (
            (0, 2, 4),
            (1, 1, 4),
            (1, 2, 3),
            ("1", 2, 4),
            (True, 2, 4),
        )
        for directory, nofollow, nonblock in invalid:
            with self.subTest(flags=(directory, nofollow, nonblock)):
                with (
                    patch.object(pub.os, "O_DIRECTORY", directory, create=True),
                    patch.object(pub.os, "O_NOFOLLOW", nofollow, create=True),
                    patch.object(pub.os, "O_NONBLOCK", nonblock, create=True),
                ):
                    self.assertFalse(pub.safe_descriptor_flags_available())

    def fake_api(self, route, method="GET", payload=None):
        self.route_calls.append((method, route, payload))
        if route == "repos/" + pub.SOURCE_REPOSITORY + "/git/commits/" + A:
            return dict(sha=A, tree={"sha": D})
        if route == "repos/" + pub.SOURCE_REPOSITORY:
            return dict(id=self.source_ids.pop(0),
                        full_name=pub.SOURCE_REPOSITORY, visibility="private",
                        private=True, archived=False, disabled=False)
        if route == "repos/" + pub.SOURCE_REPOSITORY + "/branches/main":
            return {"protected": self.main_protected,
                    "commit": {"sha": self.main_sha}}
        if route == "repos/" + pub.SOURCE_REPOSITORY + "/branches/main/protection":
            return self.protection_rules
        if (route == pub.PROTECTED_POLICY_ROUTE or
                route == pub.PROTECTED_POLICY_ROUTE.replace(
                    "?ref=main", "?ref=" + self.main_sha)):
            raw = self.protected_policy
            return dict(type="file", encoding="base64", size=len(raw),
                        content=base64.b64encode(raw).decode("ascii"),
                        sha=hashlib.sha1(b"blob " + str(len(raw)).encode("ascii")
                                         + bytes([0]) + raw).hexdigest())
        if route == "repos/trusted/ci":
            return dict(id=246810, full_name="trusted/ci", visibility=self.visibility.pop(0),
                        private=True, default_branch="main")
        if route == "repos/trusted/ci/git/blobs":
            raw = base64.b64decode(payload["content"])
            return {"sha": hashlib.sha1(b"blob " + str(len(raw)).encode("ascii")
                                        + bytes([0]) + raw).hexdigest()}
        if route == "repos/trusted/ci/git/trees":
            # A fresh file tree and its parent root tree must be distinct.
            return {"sha": E if "base_tree" in payload else D}
        if route == "repos/trusted/ci/git/trees/" + B:
            return {"sha": B, "truncated": False, "tree": [
                {"path": ".github", "mode": "040000", "type": "tree", "sha": C},
                {"path": pub.PREFIX, "mode": "040000", "type": "tree", "sha": A}]}
        if route == "repos/trusted/ci/git/trees/" + E:
            return {"sha": E, "truncated": False, "tree": [
                {"path": ".github", "mode": "040000", "type": "tree", "sha": C},
                {"path": pub.PREFIX, "mode": "040000",
                 "type": "tree", "sha": D}]}
        if route == "repos/trusted/ci/git/commits/" + F:
            return {"sha": F, "tree": {"sha": E}, "parents": [{"sha": A}]}
        if route == "repos/trusted/ci/git/ref/heads/ci/oreslang-test":
            return {"ref": "refs/heads/ci/oreslang-test",
                    "object": {"type": "commit", "sha": F}}
        mapping = {
            "repos/trusted/ci/git/ref/heads/main": {"object": {"sha": A}},
            "repos/trusted/ci/git/trees/"+B: {
                "sha": B, "truncated": False, "tree": [
                    {"path": ".github", "mode": "040000", "type": "tree",
                     "sha": C}]},
            "repos/trusted/ci/git/trees/"+E: {
                "sha": E, "truncated": False, "tree": [
                    {"path": ".github", "mode": "040000", "type": "tree",
                     "sha": C},
                    {"path": pub.PREFIX, "mode": "040000", "type": "tree",
                     "sha": D}]},
            # The synthetic fixture reuses A for existing test compatibility.
            # Distinguish each publish's main-commit lookup from its new
            # commit readback, even when one test invokes publish repeatedly.
            "repos/trusted/ci/git/commits/"+A: (
                {"sha": A, "tree": {"sha": E}, "parents": [{"sha": A}]}
                if max((i for i, (m, r, _) in enumerate(self.route_calls)
                        if m == "POST" and r == "repos/trusted/ci/git/commits"),
                       default=-1)
                   > max((i for i, (m, r, _) in enumerate(self.route_calls)
                          if m == "GET" and r == "repos/trusted/ci/git/ref/heads/main"),
                         default=-1)
                else {"tree": {"sha": B}}),
            "repos/trusted/ci/git/commits": {"sha": A},
            "repos/trusted/ci/git/refs": {
                "ref": "refs/heads/ci/oreslang-test",
                "object": {"type": "commit", "sha": A}},
            "repos/trusted/ci/git/ref/heads/ci/oreslang-test": {
                "ref": "refs/heads/ci/oreslang-test",
                "object": {"type": "commit", "sha": A}},
        }
        if route not in mapping:
            raise AssertionError("unexpected or cross-repository GitHub API route " + route)
        return mapping[route]

    def publish(self, repo="trusted/ci", branch="ci/oreslang-test"):
        with patch.object(pub, "gh_api", side_effect=self.fake_api):
            return pub.publish(repo, self.source, branch, self.root, A)

    def test_reopened_p0_blocks_legacy_write_before_git_object_creation(self):
        self.incident_mock.side_effect = pub.Denied(
            "blocking P0 incident #77 remains unresolved"
        )
        with self.assertRaisesRegex(pub.Denied, "#77 remains unresolved"):
            self.publish()
        self.incident_mock.assert_called_once_with()
        self.assertFalse(
            any(method == "POST" for method, _, _ in self.route_calls)
        )

    def verified_origin_api(self, protected=True, policy=b"trusted/ci 246810\n",
                            codeowners=True, stale=True, admins=True,
                            approvals=1, force=False, deletions=False,
                            bypasses=None, strict_checks=True, contexts=None,
                            named_checks=None, source_id=None, codeowners_file=None):
        routes = []
        if contexts is None:
            contexts = ["private-ci-gate"]
        if named_checks is None:
            named_checks = []
        if source_id is None:
            source_id = pub.SOURCE_REPOSITORY_ID
        if codeowners_file is None:
            codeowners_file = (
                "# Terminal private-export ownership rules\n"
                + "\n".join(
                    path + " @ORESoftware"
                    for path in pub.SECURITY_CODEOWNER_PATHS
                )
                + "\n"
            ).encode("utf-8")
        def fake(route, method="GET", payload=None):
            routes.append(route)
            if route == "repos/"+pub.SOURCE_REPO:
                return {"id": source_id, "full_name": pub.SOURCE_REPO, "private": True}
            if route == "repos/"+pub.SOURCE_REPO+"/branches/main":
                return {"name": "main", "protected": protected,
                        "commit": {"sha": A}}
            if route == "repos/"+pub.SOURCE_REPO+"/branches/main/protection":
                reviews = {"require_code_owner_reviews": codeowners,
                           "dismiss_stale_reviews": stale,
                           "required_approving_review_count": approvals}
                if bypasses is not None:
                    reviews["bypass_pull_request_allowances"] = bypasses
                return {"required_pull_request_reviews": reviews,
                        "required_status_checks": {
                            "strict": strict_checks,
                            "contexts": list(contexts),
                            "checks": list(named_checks),
                        },
                        "enforce_admins": {"enabled": admins},
                        "allow_force_pushes": {"enabled": force},
                        "allow_deletions": {"enabled": deletions}}
            if route == ("repos/"+pub.SOURCE_REPO+"/contents/"
                         +pub.POLICY_PATH+"?ref="+A):
                return {"path": pub.POLICY_PATH, "type": "file",
                        "encoding": "base64",
                        "content": base64.b64encode(policy).decode("ascii")}
            if route == ("repos/"+pub.SOURCE_REPO+"/contents/"
                         +pub.CODEOWNERS_PATH+"?ref="+A):
                return {"path": pub.CODEOWNERS_PATH, "type": "file",
                        "encoding": "base64",
                        "content": base64.b64encode(codeowners_file).decode("ascii")}
            return self.fake_api(route, method, payload)
        return fake, routes

    def test_origin_verification_returns_the_authenticated_main_commit(self):
        api, _ = self.verified_origin_api(protected=True)
        digest = hashlib.sha256(b"trusted/ci 246810\n").digest()
        with patch.object(pub, "gh_api", side_effect=api):
            self.assertEqual(
                ORIGINAL_VERIFY_PROTECTED_ORIGIN("trusted/ci", digest),
                A,
            )

    def test_origin_rejects_main_move_during_attestation(self):
        api, _ = self.verified_origin_api(protected=True)
        digest = hashlib.sha256(b"trusted/ci 246810\n").digest()
        calls = [0]
        def moved(route, method="GET", payload=None):
            if route == "repos/"+pub.SOURCE_REPO+"/branches/main":
                calls[0] += 1
                if calls[0] == 2:
                    return {"name": "main", "protected": True,
                            "commit": {"sha": B}}
            return api(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=moved):
            with self.assertRaisesRegex(pub.Denied, "changed during"):
                ORIGINAL_VERIFY_PROTECTED_ORIGIN("trusted/ci", digest)
        self.assertEqual(calls[0], 2)

    def test_origin_rejects_protection_change_during_attestation(self):
        api, _ = self.verified_origin_api(protected=True, approvals=2)
        digest = hashlib.sha256(b"trusted/ci 246810\n").digest()
        calls = [0]
        def changed(route, method="GET", payload=None):
            if route.endswith("/branches/main/protection"):
                calls[0] += 1
                result = api(route, method, payload)
                if calls[0] == 2:
                    result = dict(result)
                    reviews = dict(result["required_pull_request_reviews"])
                    reviews["required_approving_review_count"] = 1
                    result["required_pull_request_reviews"] = reviews
                return result
            return api(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=changed):
            with self.assertRaisesRegex(pub.Denied, "protection changed during"):
                ORIGINAL_VERIFY_PROTECTED_ORIGIN("trusted/ci", digest)
        self.assertEqual(calls[0], 2)

    def test_origin_rejects_source_repository_id_replacement(self):
        api, _ = self.verified_origin_api(
            source_id=pub.SOURCE_REPOSITORY_ID + 1
        )
        digest = hashlib.sha256(b"trusted/ci 246810\n").digest()
        with patch.object(pub, "gh_api", side_effect=api):
            with self.assertRaisesRegex(pub.Denied, "identity and privacy"):
                ORIGINAL_VERIFY_PROTECTED_ORIGIN("trusted/ci", digest)

    def test_origin_requires_strict_nonempty_required_status_checks(self):
        digest = hashlib.sha256(b"trusted/ci 246810\n").digest()
        for options in (
            {"strict_checks": False},
            {"contexts": [], "named_checks": []},
            {"contexts": [""]},
            {"contexts": [], "named_checks": [{"context": ""}]},
        ):
            with self.subTest(options=options):
                api, _ = self.verified_origin_api(**options)
                with patch.object(pub, "gh_api", side_effect=api):
                    with self.assertRaisesRegex(pub.Denied, "strict required CI"):
                        ORIGINAL_VERIFY_PROTECTED_ORIGIN("trusted/ci", digest)

    def test_origin_rejects_author_codeowner_instead_of_independent_security_owner(self):
        bad = (
            "\n".join(path + " @the1mills"
                      for path in pub.SECURITY_CODEOWNER_PATHS)
            + "\n"
        ).encode("utf-8")
        api, _ = self.verified_origin_api(codeowners_file=bad)
        digest = hashlib.sha256(b"trusted/ci 246810\n").digest()
        with patch.object(pub, "gh_api", side_effect=api):
            with self.assertRaisesRegex(pub.Denied, "independent security owner"):
                ORIGINAL_VERIFY_PROTECTED_ORIGIN("trusted/ci", digest)

    def test_origin_rejects_mixed_independent_and_author_codeowners(self):
        mixed = (
            "\n".join(path + " @ORESoftware @the1mills"
                      for path in pub.SECURITY_CODEOWNER_PATHS)
            + "\n"
        ).encode("utf-8")
        api, _ = self.verified_origin_api(codeowners_file=mixed)
        digest = hashlib.sha256(b"trusted/ci 246810\n").digest()
        with patch.object(pub, "gh_api", side_effect=api):
            with self.assertRaisesRegex(pub.Denied, "solely owned"):
                ORIGINAL_VERIFY_PROTECTED_ORIGIN("trusted/ci", digest)

    def test_origin_protection_fingerprint_handles_duplicate_context_app_ids(self):
        api, _ = self.verified_origin_api(
            contexts=[],
            named_checks=[
                {"context": "private-ci-gate", "app_id": None},
                {"context": "private-ci-gate", "app_id": 15368},
            ],
        )
        digest = hashlib.sha256(b"trusted/ci 246810\n").digest()
        with patch.object(pub, "gh_api", side_effect=api):
            self.assertEqual(
                ORIGINAL_VERIFY_PROTECTED_ORIGIN("trusted/ci", digest),
                A,
            )

    def test_origin_rejects_nonterminal_security_codeowners(self):
        valid = (
            "\n".join(path + " @ORESoftware"
                      for path in pub.SECURITY_CODEOWNER_PATHS)
            + "\n/scripts/ @the1mills\n"
        ).encode("utf-8")
        api, _ = self.verified_origin_api(codeowners_file=valid)
        digest = hashlib.sha256(b"trusted/ci 246810\n").digest()
        with patch.object(pub, "gh_api", side_effect=api):
            with self.assertRaisesRegex(pub.Denied, "exact export rules"):
                ORIGINAL_VERIFY_PROTECTED_ORIGIN("trusted/ci", digest)

    def test_policy_approval_returns_reviewed_numeric_repository_id(self):
        digest, repository_id = pub.checked_policy_approval(
            self.root, "trusted/ci"
        )
        self.assertEqual(
            digest, hashlib.sha256(b"trusted/ci 246810\n").digest()
        )
        self.assertEqual(repository_id, 246810)

    def test_repository_id_substitution_rejected_before_private_write(self):
        original = self.fake_api
        def replaced(route, method="GET", payload=None):
            result = original(route, method, payload)
            if route == "repos/trusted/ci":
                result = dict(result, id=246811)
            return result
        with patch.object(pub, "gh_api", side_effect=replaced):
            with self.assertRaisesRegex(pub.Denied, "numeric repository ID"):
                pub.publish("trusted/ci", self.source,
                            "ci/oreslang-test", self.root, A)
        self.assertFalse(any(method == "POST" for method, _, _ in self.route_calls))

    def test_origin_main_must_be_protected_before_export(self):
        api, routes = self.verified_origin_api(protected=False)
        with patch.object(pub, "verify_protected_origin",
                          side_effect=ORIGINAL_VERIFY_PROTECTED_ORIGIN):
            with patch.object(pub, "gh_api", side_effect=api):
                with patch.object(pub, "collect_source") as collect:
                    with self.assertRaisesRegex(pub.Denied, "not protected"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A)
                    collect.assert_not_called()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))
        self.assertNotIn("repos/"+pub.SOURCE_REPO+"/contents/"
                         +pub.POLICY_PATH+"?ref="+A, routes)

    def test_origin_main_requires_real_codeowner_and_admin_enforcement(self):
        for rule in ("codeowners", "stale", "admins"):
            with self.subTest(rule=rule):
                options = {rule: False}
                api, routes = self.verified_origin_api(**options)
                with patch.object(pub, "verify_protected_origin",
                                  side_effect=ORIGINAL_VERIFY_PROTECTED_ORIGIN):
                    with patch.object(pub, "gh_api", side_effect=api):
                        with patch.object(pub, "collect_source") as collect:
                            with self.assertRaisesRegex(pub.Denied, "CODEOWNER"):
                                pub.publish("trusted/ci", self.source,
                                            "ci/oreslang-test", self.root, A)
                            collect.assert_not_called()
                self.assertNotIn("repos/"+pub.SOURCE_REPO+"/contents/"
                                 +pub.POLICY_PATH+"?ref="+A, routes)
                self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_origin_main_rejects_force_push_delete_and_review_bypasses(self):
        for config in ({"approvals": 0}, {"force": True},
                       {"deletions": True},
                       {"bypasses": {"users": ["someone"], "teams": [], "apps": []}},
                       {"bypasses": {"users": "invalid"}}):
            with self.subTest(config=config):
                api, routes = self.verified_origin_api(**config)
                with patch.object(pub, "verify_protected_origin",
                                  side_effect=ORIGINAL_VERIFY_PROTECTED_ORIGIN):
                    with patch.object(pub, "gh_api", side_effect=api):
                        with patch.object(pub, "collect_source") as collect:
                            with self.assertRaises(pub.Denied):
                                pub.publish("trusted/ci", self.source,
                                            "ci/oreslang-test", self.root, A)
                            collect.assert_not_called()
                self.assertNotIn(
                    "repos/"+pub.SOURCE_REPO+"/contents/"
                    +pub.POLICY_PATH+"?ref="+A, routes)
                self.assertFalse(any(method == "POST"
                                     for method, _, _ in self.route_calls))

    def test_origin_protection_api_permission_denial_rejects_export(self):
        api, _ = self.verified_origin_api()
        def denied(route, method="GET", payload=None):
            if route.endswith("/branches/main/protection"):
                raise pub.Denied("GitHub protection settings API unavailable")
            return api(route, method, payload)
        with patch.object(pub, "verify_protected_origin",
                          side_effect=ORIGINAL_VERIFY_PROTECTED_ORIGIN):
            with patch.object(pub, "gh_api", side_effect=denied):
                with patch.object(pub, "collect_source") as collect:
                    with self.assertRaisesRegex(pub.Denied, "unavailable"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A)
                    collect.assert_not_called()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_origin_main_must_match_local_approved_policy(self):
        api, _ = self.verified_origin_api(
            protected=True, policy=b"# no authorized destination\n")
        with patch.object(pub, "verify_protected_origin",
                          side_effect=ORIGINAL_VERIFY_PROTECTED_ORIGIN):
            with patch.object(pub, "gh_api", side_effect=api):
                with patch.object(pub, "collect_source") as collect:
                    with self.assertRaisesRegex(pub.Denied, "diverges"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A)
                    collect.assert_not_called()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_protected_origin_verification_before_every_write(self):
        api, routes = self.verified_origin_api(protected=True)
        with patch.object(pub, "verify_protected_origin",
                          side_effect=ORIGINAL_VERIFY_PROTECTED_ORIGIN):
            with patch.object(pub, "gh_api", side_effect=api):
                sha, count = pub.publish("trusted/ci", self.source,
                                         "ci/oreslang-test", self.root, A)
        self.assertEqual((sha, count), (A, 1))
        branch_reads = [r for r in routes
                        if r == "repos/"+pub.SOURCE_REPO+"/branches/main"]
        # Every attestation reads main twice (start/end), and publish performs
        # one initial attestation plus one before each of five writes.
        self.assertEqual(len(branch_reads), 12)
        protection_reads = [r for r in routes
                            if r == "repos/"+pub.SOURCE_REPO
                            +"/branches/main/protection"]
        self.assertEqual(len(protection_reads), 12)

    def test_protected_origin_recheck_rejects_last_minute_revocation(self):
        api, routes = self.verified_origin_api(protected=True)
        calls = [0]
        def revoke(route, method="GET", payload=None):
            if route == "repos/"+pub.SOURCE_REPO+"/branches/main":
                calls[0] += 1
                # Reads 1-2 are the initial stable attestation. Revoke at the
                # start of the per-write attestation before the first blob.
                if calls[0] == 3:
                    return {"name": "main", "protected": False,
                            "commit": {"sha": A}}
            return api(route, method, payload)
        with patch.object(pub, "verify_protected_origin",
                          side_effect=ORIGINAL_VERIFY_PROTECTED_ORIGIN):
            with patch.object(pub, "gh_api", side_effect=revoke):
                with self.assertRaisesRegex(pub.Denied, "not protected"):
                    pub.publish("trusted/ci", self.source,
                                "ci/oreslang-test", self.root, A)
        self.assertEqual(calls[0], 3)
        self.assertFalse(any(r == "repos/trusted/ci/git/refs"
                             for m, r, _ in self.route_calls if m == "POST"))

    def test_protected_origin_revocation_before_first_write_blocks_all_posts(self):
        calls = [0]
        def authority(*args, **kwargs):
            calls[0] += 1
            if calls[0] > 1:
                raise pub.Denied("source main is not protected; CODEOWNER approval is unenforced")
            return A
        with patch.object(pub, "verify_protected_origin", side_effect=authority):
            with self.assertRaisesRegex(pub.Denied, "not protected"):
                self.publish()
        self.assertGreaterEqual(calls[0], 2)
        self.assertFalse(any(method == "POST"
                             for method, _, _ in self.route_calls))

    def test_protected_origin_revocation_after_blob_blocks_next_write(self):
        original = self.fake_api
        revoked = [False]
        def api(route, method="GET", payload=None):
            result = original(route, method, payload)
            if method == "POST" and route == "repos/trusted/ci/git/blobs":
                revoked[0] = True
            return result
        def authority(*args, **kwargs):
            if revoked[0]:
                raise pub.Denied("source main is not protected; CODEOWNER approval is unenforced")
            return A
        with patch.object(pub, "verify_protected_origin", side_effect=authority):
            with patch.object(pub, "gh_api", side_effect=api):
                with self.assertRaisesRegex(pub.Denied, "not protected"):
                    pub.publish("trusted/ci", self.source,
                                "ci/oreslang-test", self.root, A)
        writes = [route for method, route, _ in self.route_calls
                  if method == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])

    def test_git_tree_proof_exactly_matches_all_local_files(self):
        data = (self.source / "hello.ores").read_bytes()
        git_blob = hashlib.sha1(
            b"blob "+str(len(data)).encode("ascii")+bytes([0])+data
        ).hexdigest()
        tree = [{"path": "hello.ores", "type": "blob",
                 "mode": "100644", "sha": git_blob}]
        seen = []
        def origin_api(route, method="GET", payload=None):
            seen.append(route)
            if route == "repos/"+pub.SOURCE_REPO+"/git/commits/"+A:
                return {"sha": A, "tree": {"sha": D}}
            if route == "repos/"+pub.SOURCE_REPO+"/git/trees/"+D+"?recursive=1":
                return {"sha": D, "truncated": False, "tree": tree}
            raise AssertionError("unexpected origin route: "+route)
        with patch.object(pub, "gh_api", side_effect=origin_api):
            self.assertEqual(
                ORIGINAL_VERIFY_EXACT_SOURCE_TREE(
                    [("hello.ores", data, "100644")], A), D)
            with self.assertRaisesRegex(pub.Denied, "differs"):
                ORIGINAL_VERIFY_EXACT_SOURCE_TREE(
                    [("hello.ores", data+b"dirty", "100644")], A)
            with self.assertRaisesRegex(pub.Denied, "differs"):
                ORIGINAL_VERIFY_EXACT_SOURCE_TREE(
                    [("hello.ores", data, "100755")], A)
            with self.assertRaisesRegex(pub.Denied, "differs"):
                ORIGINAL_VERIFY_EXACT_SOURCE_TREE(
                    [("hello.ores", data, "100644"),
                     ("untracked.secret", b"secret", "100644")], A)
            with self.assertRaisesRegex(pub.Denied, "differs"):
                ORIGINAL_VERIFY_EXACT_SOURCE_TREE([], A)
        self.assertTrue(seen)

    def test_git_tree_attestation_refuses_truncation_and_symlinks(self):
        data = (self.source / "hello.ores").read_bytes()
        def fake(route, method="GET", payload=None):
            if route.endswith("/git/commits/"+A):
                return {"sha": A, "tree": {"sha": D}}
            if route.endswith("/git/trees/"+D+"?recursive=1"):
                return {"sha": D, "truncated": True, "tree": []}
            raise AssertionError(route)
        with patch.object(pub, "gh_api", side_effect=fake):
            with self.assertRaisesRegex(pub.Denied, "incomplete"):
                ORIGINAL_VERIFY_EXACT_SOURCE_TREE(
                    [("hello.ores", data, "100644")], A)
        def symlink(route, method="GET", payload=None):
            if route.endswith("/git/commits/"+A):
                return {"sha": A, "tree": {"sha": D}}
            if route.endswith("/git/trees/"+D+"?recursive=1"):
                return {"sha": D, "truncated": False,
                        "tree": [{"path":"link", "type":"blob",
                                  "mode":"120000", "sha": B}]}
            raise AssertionError(route)
        with patch.object(pub, "gh_api", side_effect=symlink):
            with self.assertRaisesRegex(pub.Denied, "symlink"):
                ORIGINAL_VERIFY_EXACT_SOURCE_TREE(
                    [("hello.ores", data, "100644")], A)

    def test_publisher_rejects_mismatched_uploaded_tree_before_branch(self):
        # GitHub returns a different tree SHA even though blobs matched.
        self.source_tree_mock.return_value = C
        with self.assertRaisesRegex(pub.Denied, "uploaded source tree differs"):
            self.publish()
        self.assertNotIn("repos/trusted/ci/git/refs",
                         [route for method, route, _ in self.route_calls
                          if method == "POST"])

    def test_source_commit_is_mandatory_exact_sha(self):
        with patch.object(pub, "collect_source") as source:
            with self.assertRaises(pub.Denied):
                pub.publish("trusted/ci", self.source, "ci/oreslang-test",
                            self.root, "main")
            source.assert_not_called()

    def test_only_exact_private_repo_write_routes_and_new_ref(self):
        sha, count = self.publish()
        self.assertEqual((sha, count), (F, 1))
        writes = [(m, r, p) for m, r, p in self.route_calls if m == "POST"]
        self.assertEqual([r for _, r, _ in writes], [
            "repos/trusted/ci/git/blobs", "repos/trusted/ci/git/trees",
            "repos/trusted/ci/git/trees", "repos/trusted/ci/git/commits",
            "repos/trusted/ci/git/refs"])
        self.assertEqual(writes[-1][2]["ref"], "refs/heads/ci/oreslang-test")
        self.assertEqual(writes[1][2]["tree"][0]["path"], "hello.ores")
        self.assertNotIn("base_tree", writes[1][2])
        self.assertEqual(writes[2][2]["tree"], [
            {"path": "private-oreslang-source", "mode": "040000",
             "type": "tree", "sha": D}])
        self.assertEqual(writes[2][2]["base_tree"], B)
        self.assertEqual(writes[3][2]["tree"], E)
        self.assertIn("Source-Commit: " + A, writes[3][2]["message"])
        self.assertIn("Source-Tree: " + D, writes[3][2]["message"])
        self.assertTrue(all(r.startswith("repos/trusted/ci") for _, r, _ in writes))


    def test_destination_root_tree_readback_rejects_mismatch_before_commit(self):
        original = self.fake_api
        for tamper in [
            {"sha": E, "truncated": True, "tree": [
                {"path": pub.PREFIX, "mode": "040000", "type": "tree", "sha": D}]},
            {"sha": E, "truncated": False, "tree": [
                {"path": pub.PREFIX, "mode": "040000", "type": "tree", "sha": B}]},
            {"sha": E, "truncated": False, "tree": []},
            {"sha": E, "truncated": False, "tree": [
                {"path": pub.PREFIX, "mode": "040000", "type": "tree", "sha": D},
                {"path": pub.PREFIX, "mode": "040000", "type": "tree", "sha": D}]},
            {"sha": B, "truncated": False, "tree": [
                {"path": pub.PREFIX, "mode": "040000", "type": "tree", "sha": D}]},
        ]:
            with self.subTest(tree=tamper):
                self.route_calls.clear()
                def mutate(route, method="GET", payload=None):
                    if route == "repos/trusted/ci/git/trees/" + E:
                        return tamper
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=mutate):
                    with self.assertRaisesRegex(pub.Denied, "destination root"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A, D)
                self.assertFalse(any(r in (
                    "repos/trusted/ci/git/commits", "repos/trusted/ci/git/refs")
                    for method, r, _ in self.route_calls if method == "POST"))

    def test_destination_cannot_rewrite_unrelated_ci_workflows(self):
        original = self.fake_api
        for changed in [
            # A malicious or stale root tree silently rewrites CI workflows.
            [{"path": ".github", "mode": "040000", "type": "tree", "sha": A}],
            # GitHub returns the new subtree but omits existing workflows.
            [],
            # Even a new root-level file is outside the authorized operation.
            [{"path": ".github", "mode": "040000", "type": "tree", "sha": C},
             {"path": "README.md", "mode": "100644", "type": "blob", "sha": A}],
        ]:
            with self.subTest(changed=changed):
                self.route_calls.clear()
                replacement = {"sha": E, "truncated": False, "tree": changed + [
                    {"path": pub.PREFIX, "mode": "040000",
                     "type": "tree", "sha": D}]}
                def mutate(route, method="GET", payload=None):
                    if route == "repos/trusted/ci/git/trees/" + E:
                        return replacement
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=mutate):
                    with self.assertRaisesRegex(pub.Denied, "unrelated CI files"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A, D)
                self.assertFalse(any(
                    method == "POST" and route == "repos/trusted/ci/git/commits"
                    for method, route, _ in self.route_calls))

    def test_destination_base_tree_readback_rejects_malformed_entries(self):
        original = self.fake_api
        for corrupted in [
            {"sha": B, "truncated": True, "tree": []},
            {"sha": B, "truncated": False, "tree": [
                {"path": ".github", "mode": "040000", "type": "tree", "sha": C},
                {"path": ".github", "mode": "040000", "type": "tree", "sha": C}]},
            {"sha": B, "truncated": False, "tree": [
                {"path": "../escape", "mode": "100644", "type": "blob", "sha": C}]},
            {"sha": B, "truncated": False, "tree": [
                {"path": "null\x00name", "mode": "100644",
                 "type": "blob", "sha": C}]},
        ]:
            with self.subTest(corrupted=corrupted):
                self.route_calls.clear()
                def mutate(route, method="GET", payload=None):
                    if route == "repos/trusted/ci/git/trees/" + B:
                        return corrupted
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=mutate):
                    with self.assertRaisesRegex(pub.Denied, "destination root"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A, D)
                self.assertFalse(any(
                    method == "POST" and route == "repos/trusted/ci/git/commits"
                    for method, route, _ in self.route_calls))

    def test_destination_commit_readback_rejects_mismatch_before_ref(self):
        original = self.fake_api
        for tamper in [
            {"sha": F, "tree": {"sha": B}, "parents": [{"sha": A}]},
            {"sha": F, "tree": {"sha": E}, "parents": [{"sha": B}]},
            {"sha": F, "tree": {"sha": E}, "parents": []},
            {"sha": A, "tree": {"sha": E}, "parents": [{"sha": A}]},
        ]:
            with self.subTest(commit=tamper):
                self.route_calls.clear()
                def mutate(route, method="GET", payload=None):
                    if route == "repos/trusted/ci/git/commits/" + F:
                        return tamper
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=mutate):
                    with self.assertRaisesRegex(pub.Denied, "destination commit"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A, D)
                self.assertFalse(any(
                    method == "POST" and route == "repos/trusted/ci/git/refs"
                    for method, route, _ in self.route_calls))

    def test_create_ref_receipt_must_match_exact_commit_before_readback(self):
        original = self.fake_api
        for receipt in [
            {"ref": "refs/heads/ci/oreslang-test",
             "object": {"type": "commit", "sha": A}},
            {"ref": "refs/heads/main",
             "object": {"type": "commit", "sha": F}},
            {"ref": "refs/heads/ci/oreslang-test",
             "object": {"type": "tag", "sha": F}},
            {"ref": "refs/heads/ci/oreslang-test"},
        ]:
            with self.subTest(receipt=receipt):
                self.route_calls.clear()
                def mutate(route, method="GET", payload=None):
                    if route == "repos/trusted/ci/git/refs" and method == "POST":
                        self.route_calls.append((method, route, payload))
                        return receipt
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=mutate):
                    with self.assertRaisesRegex(pub.Denied, "exact isolated CI"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A, D)
                self.assertFalse(any(
                    method == "GET"
                    and route == "repos/trusted/ci/git/ref/heads/ci/oreslang-test"
                    for method, route, _ in self.route_calls))

    def test_ref_readback_rejects_mismatched_new_branch_target(self):
        original = self.fake_api
        for tamper in [
            {"ref": "refs/heads/ci/oreslang-test",
             "object": {"type": "commit", "sha": A}},
            {"ref": "refs/heads/main",
             "object": {"type": "commit", "sha": F}},
            {"ref": "refs/heads/ci/oreslang-test",
             "object": {"type": "tag", "sha": F}},
        ]:
            with self.subTest(ref=tamper):
                self.route_calls.clear()
                def mutate(route, method="GET", payload=None):
                    if route == "repos/trusted/ci/git/ref/heads/ci/oreslang-test":
                        return tamper
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=mutate):
                    with self.assertRaisesRegex(pub.Denied, "created private CI branch"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A, D)
                self.assertTrue(any(
                    method == "POST" and route == "repos/trusted/ci/git/refs"
                    for method, route, _ in self.route_calls))
                # A post-create mismatch may leave a ref requiring an
                # independent cleanup; do not report successful publication.

    def test_existing_stale_files_cannot_survive_clean_source_snapshot(self):
        # Assume base_tree contains a stale private-oreslang-source/secret.ores.
        # A new isolated source tree MUST NOT be based on that default tree.
        (self.source / "current.ores").write_text("new source")
        self.publish()
        tree_writes = [payload for method, route, payload in self.route_calls
                       if method == "POST" and route.endswith("/git/trees")]
        self.assertEqual(len(tree_writes), 2)
        self.assertNotIn("base_tree", tree_writes[0])
        self.assertEqual([item["path"] for item in tree_writes[0]["tree"]],
                         ["current.ores", "hello.ores"])
        self.assertEqual(tree_writes[1]["tree"], [
            {"path": pub.PREFIX, "mode": "040000", "type": "tree", "sha": D}])
        self.assertEqual(tree_writes[1]["base_tree"], B)

    def test_publish_calls_source_identity_function_before_source_walk(self):
        # A local path variable named checked_source previously shadowed the
        # identity-check function, making every authorized publish fail with
        # UnboundLocalError before any GitHub upload.
        original = pub.checked_source
        with patch.object(pub, "checked_source", wraps=original) as verify:
            self.publish()
        self.assertGreaterEqual(verify.call_count, 2)

    def test_unrecognized_source_commit_fails_before_upload(self):
        original = self.fake_api
        def source_commit_missing(route, method="GET", payload=None):
            if route == "repos/" + pub.SOURCE_REPOSITORY + "/git/commits/" + A:
                raise pub.Denied("source commit missing")
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=source_commit_missing):
            with self.assertRaisesRegex(pub.Denied, "source commit missing"):
                pub.publish("trusted/ci", self.source, "ci/oreslang-test", self.root, A, D)
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_source_commit_tree_mismatch_fails_before_upload(self):
        original = self.fake_api
        for response in ({"sha": A, "tree": {"sha": C}},
                         {"sha": C, "tree": {"sha": D}},
                         {"sha": A, "tree": None},
                         {"sha": A}):
            with self.subTest(response=response):
                self.route_calls.clear()
                def spoofed(route, method="GET", payload=None):
                    if route == "repos/" + pub.SOURCE_REPOSITORY + "/git/commits/" + A:
                        return response
                    return original(route, method, payload)
                with patch.object(pub, "gh_api", side_effect=spoofed):
                    with self.assertRaisesRegex(pub.Denied, "source commit"):
                        pub.publish("trusted/ci", self.source,
                                    "ci/oreslang-test", self.root, A, D)
                self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_missing_archived_or_disabled_metadata_fails_closed(self):
        for route_to_break in ("source", "destination"):
            for missing in ("archived", "disabled"):
                with self.subTest(repo=route_to_break, field=missing):
                    self.route_calls.clear()
                    original = self.fake_api

                    def incomplete(route, method="GET", payload=None):
                        response = original(route, method, payload)
                        target = (route == "repos/" + pub.SOURCE_REPOSITORY
                                  if route_to_break == "source"
                                  else route == "repos/trusted/ci")
                        if target:
                            response.pop(missing)
                        return response

                    with patch.object(pub, "gh_api", side_effect=incomplete):
                        with self.assertRaisesRegex(pub.Denied, "identity"):
                            pub.publish("trusted/ci", self.source,
                                        "ci/oreslang-test", self.root, A, D)
                    self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_security_sensitive_mirror_files_require_codeowner_review(self):
        rules = MODULE.parent.parent / ".github" / "CODEOWNERS"
        entries = {
            line.split()[0]: line.split()[1:]
            for line in rules.read_text().splitlines()
            if line.strip() and not line.lstrip().startswith("#")
        }
        paths = {
            "/.github/CODEOWNERS",
            "/.github/private-ci-approved-repositories.txt",
            "/.github/workflows/private-ci-mirror-preflight.yml",
            "/scripts/publish-private-ci-source.py",
            "/scripts/test-publish-private-ci-source.py",
            "/scripts/check-private-ci-destination.sh",
            "/scripts/run-in-private-ci-destination.sh",
            "/scripts/test-private-ci-destination.sh",
            "/scripts/ci_private_mirror_preflight.py",
            "/tests/test_ci_private_mirror_preflight.py",
            "/docs/security/CI_PRIVATE_SOURCE_MIRRORING.md",
            "/docs/PRIVATE_CI_MIRRORS.md",
        }
        for path in paths:
            with self.subTest(path=path):
                self.assertIn("@ORESoftware", entries.get(path, []),
                              "private source export controls need codeowner review")

    def test_shell_preflight_pins_match_reviewed_python_publisher(self):
        # A second caller may trust the Bash preflight without invoking the
        # Python publisher. Their immutable destination pins must stay equal.
        script = MODULE.with_name("check-private-ci-destination.sh").read_text()
        listed = re.findall(
            r"^  ([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)[)] expected_id=([0-9]+) ;;$",
            script, flags=re.MULTILINE)
        self.assertEqual({name: int(repo_id) for name, repo_id in listed},
                         pub.PINNED_DESTINATION_IDS)

    def test_candidate_id_pin_is_not_local_policy_approval(self):
        candidate = "ores-dummy-org-oreslang-stack/ores-dummy-org-oreslang-stack-infra"
        self.approval.write_text("# intentionally no private CI destinations\n")
        with patch.object(pub, "gh_api", side_effect=AssertionError(
                "no network/API call allowed for denied policy")):
            with self.assertRaisesRegex(pub.Denied, "approval was revoked or absent"):
                pub.checked_policy_fingerprint(self.root, candidate)
        self.assertEqual([], self.route_calls)

    def test_candidate_destination_requires_separate_policy_approval(self):
        candidate = ("ores-dummy-org-oreslang-stack/"
                     "ores-dummy-org-oreslang-stack-infra")
        self.assertEqual(pub.PINNED_DESTINATION_IDS[candidate], 1412142815)
        # The immutable-ID pin alone grants no export permission. A missing
        # protected-branch policy must reject BEFORE any repository or Git
        # API call, including the first upload.
        with patch.object(pub, "require_preflight",
                          side_effect=pub.Denied("destination not approved")):
            with self.assertRaisesRegex(pub.Denied, "not approved"):
                self.publish(repo=candidate)
        self.assertEqual(self.route_calls, [])

    def test_candidate_destination_replacement_id_denied_before_write(self):
        candidate = ("ores-dummy-org-oreslang-stack/"
                     "ores-dummy-org-oreslang-stack-infra")
        expected_id = pub.PINNED_DESTINATION_IDS[candidate]
        self.assertEqual(expected_id, 1412142815)
        for invalid_id in (expected_id + 1, None, str(expected_id), False):
            with self.subTest(repo_id=invalid_id):
                self.route_calls.clear()
                metadata = {
                    "id": invalid_id, "full_name": candidate,
                    "visibility": "private", "private": True,
                    "archived": False, "disabled": False
                }
                with patch.object(pub, "gh_api", return_value=metadata):
                    with self.assertRaisesRegex(pub.Denied, "numeric identity"):
                        pub.checked_repo(candidate)
                self.assertEqual(self.route_calls, [])

    def test_same_slug_but_different_destination_id_aborts_before_upload(self):
        self.destination_ids = [987654321]
        with self.assertRaisesRegex(pub.Denied, "numeric identity"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_destination_id_flip_aborts_before_later_writes(self):
        self.destination_ids = [123456789, 123456789, 123456789, 987654321]
        with self.assertRaisesRegex(pub.Denied, "numeric identity"):
            self.publish()
        self.assertEqual([r for m, r, _ in self.route_calls if m == "POST"],
                         ["repos/trusted/ci/git/blobs"])

    def test_unknown_or_malformed_destination_id_denied(self):
        for identity in (None, "123456789", False):
            with self.subTest(identity=identity):
                self.route_calls.clear()
                self.destination_ids = [identity]
                with self.assertRaisesRegex(pub.Denied, "numeric identity"):
                    self.publish()
                self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_source_repo_id_mismatch_refuses_private_export(self):
        self.source_ids = [987654321]
        with self.assertRaisesRegex(pub.Denied, "numeric identity"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_source_repo_identity_change_stops_before_next_write(self):
        self.source_ids = [pub.SOURCE_REPOSITORY_ID,
                           pub.SOURCE_REPOSITORY_ID, 987654321]
        with self.assertRaisesRegex(pub.Denied, "numeric identity"):
            self.publish()
        self.assertEqual([r for m, r, _ in self.route_calls if m == "POST"],
                         ["repos/trusted/ci/git/blobs"])

    def test_unlisted_destination_id_denied_even_if_policy_mentions_slug(self):
        with patch.dict(pub.PINNED_DESTINATION_IDS, {}, clear=True):
            with self.assertRaisesRegex(pub.Denied, "not approved"):
                self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_destination_subtree_mismatch_cannot_publish_ci_ref(self):
        original = self.fake_api

        def wrong_tree(route, method="GET", payload=None):
            if (route == "repos/trusted/ci/git/trees"
                    and method == "POST" and "base_tree" not in payload):
                self.route_calls.append((method, route, payload))
                return {"sha": C}
            return original(route, method, payload)

        with patch.object(pub, "gh_api", side_effect=wrong_tree):
            with self.assertRaisesRegex(pub.Denied, "subtree differs"):
                pub.publish("trusted/ci", self.source, "ci/oreslang-test", self.root, A, D)
        writes = [r for m, r, _ in self.route_calls if m == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs",
                                  "repos/trusted/ci/git/trees"])
        self.assertFalse(any(r.endswith("/git/refs") for r in writes))

    def test_git_provenance_does_not_use_replacement_objects_or_global_config(self):
        files = pub.collect_source(self.source, self.source,
                                   omit_checkout_metadata=True)
        tree = pub.snapshot_git_tree_sha(files)
        captured = []

        def simulated_git(args, **kwargs):
            captured.append((args, kwargs))
            response = str(self.source.resolve()) + "\n" + A + "\n" + tree + "\n"
            return subprocess.CompletedProcess(args, 0, stdout=response, stderr="")

        with patch.dict("os.environ", {
                "GIT_DIR": "/tmp/malicious-git-dir",
                "GIT_NO_REPLACE_OBJECTS": "0",
                "GIT_CONFIG_GLOBAL": "/tmp/malicious-git-config"}):
            with patch.object(pub.subprocess, "run",
                              side_effect=simulated_git):
                self.assertEqual(pub.require_source_tree_match(
                    self.source, self.source, files), (A, tree))
        self.assertEqual(len(captured), 1)
        env = captured[0][1]["env"]
        self.assertEqual(env["GIT_NO_REPLACE_OBJECTS"], "1")
        self.assertEqual(env["GIT_CONFIG_NOSYSTEM"], "1")
        self.assertEqual(env["GIT_CONFIG_GLOBAL"], pub.os.devnull)
        self.assertNotIn("GIT_DIR", env)

    def test_actual_git_tree_matches_committed_nested_snapshot(self):
        # Independent fixture: do not fake Git's HEAD^{tree}, proving the
        # in-memory snapshot uses Git's directory, mode and blob hashing.
        with tempfile.TemporaryDirectory() as root_text:
            root = Path(root_text)
            (root / "nested").mkdir()
            (root / "nested" / "data.ores").write_bytes(b"nested\n")
            (root / "run.sh").write_bytes(b"#!/bin/sh\nexit 0\n")
            (root / "run.sh").chmod(0o755)
            subprocess.run(["git", "init", "-q", str(root)],
                           check=True, capture_output=True)
            subprocess.run(["git", "-C", str(root), "add", "--all"],
                           check=True, capture_output=True)
            subprocess.run(["git", "-C", str(root),
                            "-c", "user.name=CI",
                            "-c", "user.email=ci@example.invalid",
                            "commit", "-qm", "fixture"],
                           check=True, capture_output=True)
            files = pub.collect_source(root, root, omit_checkout_metadata=True)
            source_commit, actual = self.real_tree_gate(root, root, files)
            expected_commit = subprocess.run(
                ["git", "-C", str(root), "rev-parse", "HEAD"],
                check=True, capture_output=True, text=True).stdout.strip()
            self.assertEqual(source_commit, expected_commit)
            expected = subprocess.run(
                ["git", "-C", str(root), "rev-parse", "HEAD^{tree}"],
                check=True, capture_output=True, text=True).stdout.strip()
            self.assertEqual(actual, expected)

            # GIT_DIR and GIT_WORK_TREE are caller-controlled. They must not
            # redirect provenance to a different repository's HEAD.
            with tempfile.TemporaryDirectory() as fake_root:
                bogus = Path(fake_root)
                subprocess.run(["git", "init", "-q", str(bogus)],
                               check=True, capture_output=True)
                with patch.dict("os.environ", {
                        "GIT_DIR": str(bogus / ".git"),
                        "GIT_WORK_TREE": str(bogus)}):
                    self.assertEqual(self.real_tree_gate(root, root, files),
                                     (source_commit, expected))

            (root / "nested" / "data.ores").write_bytes(b"changed\n")
            dirty = pub.collect_source(root, root, omit_checkout_metadata=True)
            with self.assertRaisesRegex(pub.Denied, "differs"):
                self.real_tree_gate(root, root, dirty)

            # Restoring the tracked file but adding an untracked file is
            # likewise rejected instead of exporting unrelated private bytes.
            (root / "nested" / "data.ores").write_bytes(b"nested\n")
            (root / "extra-secret.txt").write_text("untracked")
            dirty = pub.collect_source(root, root, omit_checkout_metadata=True)
            with self.assertRaisesRegex(pub.Denied, "differs"):
                self.real_tree_gate(root, root, dirty)

            with self.assertRaisesRegex(pub.Denied, "checkout root"):
                self.real_tree_gate(root / "nested", root, files)

    def test_public_visibility_aborts_before_any_write(self):
        self.visibility = ["public"]
        with self.assertRaises(pub.Denied):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_visibility_flip_aborts_before_next_write(self):
        # Initial admission, base metadata and first blob must be private.
        # The fourth identity recheck rejects before constructing a root tree.
        self.visibility = ["private", "private", "private", "public"]
        with self.assertRaises(pub.Denied):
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
                pub.publish("trusted/ci", self.source, "ci/oreslang-test", self.root, A)
        writes = [r for m, r, _ in self.route_calls if m == "POST"]
        self.assertEqual(writes, ["repos/trusted/ci/git/blobs"])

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
        for repo, branch in [("public/test;evil", "ci/oreslang-test"),
                             ("trusted/ci", "main"),
                             ("trusted/ci", "refs/heads/main"),
                             ("trusted/ci", "ci/other")]:
            with self.subTest(repo=repo, branch=branch):
                with self.assertRaises(pub.Denied):
                    self.publish(repo, branch)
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
        outside.write_text("trusted/ci 246810\n")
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
        (outside / "private-ci-approved-repositories.txt").write_text("trusted/ci 246810\n")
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
        outside.write_text("trusted/ci 246810\n")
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
                pub.publish("trusted/ci", self.source, "ci/oreslang-test", self.root, A)
        self.assertFalse(any(r.endswith("/git/refs") for _, r, _ in self.route_calls))

    def test_valid_looking_but_incorrect_blob_sha_is_rejected(self):
        original = self.fake_api
        def wrong(route, method="GET", payload=None):
            if route == "repos/trusted/ci/git/blobs":
                return {"sha": C}
            return original(route, method, payload)
        with patch.object(pub, "gh_api", side_effect=wrong):
            with self.assertRaisesRegex(pub.Denied, "digest"):
                pub.publish("trusted/ci", self.source, "ci/oreslang-test", self.root, A)
        self.assertFalse(any(r.endswith("/git/refs") for _, r, _ in self.route_calls))

    def test_candidate_checkout_can_be_separate_from_trusted_publisher(self):
        # Publisher code/policy live under self.root, candidate source in a
        # different checkout. Unit test substitutes the exact remote HEAD
        # proof, which is separately exercised against real Git above.
        with tempfile.TemporaryDirectory() as external:
            candidate = Path(external)
            (candidate / "outside.ores").write_text("private data")
            with patch.object(pub, "gh_api", side_effect=self.fake_api):
                with self.assertRaisesRegex(pub.Denied, "trusted checkout"):
                    pub.publish("trusted/ci", candidate, "ci/oreslang-test", self.root, A)
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_python_preflight_never_executes_checkout_controlled_bash(self):
        guard = self.root / "scripts" / "check-private-ci-destination.sh"
        guard.parent.mkdir(exist_ok=True)
        guard.write_text("#!/bin/bash\nexit 99\n")
        with patch.object(pub, "gh_api", side_effect=self.fake_api):
            with patch.object(pub.subprocess, "run",
                              side_effect=AssertionError("checkout code executed")) as run:
                self.real_preflight("trusted/ci", self.root)
                run.assert_not_called()
        self.assertEqual([(method, route) for method, route, _ in self.route_calls],
                         [("GET", "repos/trusted/ci")])

    def test_python_preflight_denies_unapproved_without_running_shell(self):
        self.approval.write_text("# approval revoked\n")
        with patch.object(pub, "gh_api", side_effect=self.fake_api):
            with patch.object(pub.subprocess, "run",
                              side_effect=AssertionError("checkout code executed")) as run:
                with self.assertRaisesRegex(pub.Denied, "revoked or absent"):
                    self.real_preflight("trusted/ci", self.root)
                run.assert_not_called()
        self.assertEqual(self.route_calls, [])

    def test_python_preflight_denies_replaced_destination_without_shell(self):
        self.destination_ids = [987654321]
        with patch.object(pub, "gh_api", side_effect=self.fake_api):
            with patch.object(pub.subprocess, "run",
                              side_effect=AssertionError("checkout code executed")) as run:
                with self.assertRaisesRegex(pub.Denied, "numeric identity"):
                    self.real_preflight("trusted/ci", self.root)
                run.assert_not_called()

    def test_denied_preflight_halts_before_api(self):
        with patch.object(pub, "require_preflight", side_effect=pub.Denied("not approved")):
            with self.assertRaisesRegex(pub.Denied, "not approved"):
                self.publish()
        self.assertEqual(self.route_calls, [])

    def test_oversized_source_file_rejected(self):
        (self.source / "large").write_bytes(b"x" * (pub.MAX_SINGLE + 1))
        with self.assertRaises(pub.Denied):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))

    def test_exact_checkout_skips_only_real_root_git_metadata(self):
        # Normal Git checkouts contain a .git directory. Without a narrowly
        # scoped exception the exact-tree proof cannot run on real checkouts.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            metadata = root / ".git"
            metadata.mkdir()
            (metadata / "config").write_text("do not export\n")
            (root / "hello.ores").write_text("source\n")
            with self.assertRaisesRegex(pub.Denied, "unsupported name"):
                pub.collect_source(root, root)
            collected = pub.collect_source(root, root, omit_checkout_metadata=True)
            self.assertEqual([(p, data) for p, data, _ in collected],
                             [("hello.ores", b"source\n")])
            self.assertFalse(any(".git" in p for p, _, _ in collected))
            nested = root / "nested"
            nested.mkdir()
            (nested / ".git").mkdir()
            with self.assertRaisesRegex(pub.Denied, "unsupported name"):
                pub.collect_source(root, root, omit_checkout_metadata=True)

            (nested / ".git").rmdir()
            (metadata / "config").unlink()
            metadata.rmdir()
            metadata.symlink_to(nested, target_is_directory=True)
            with self.assertRaisesRegex(pub.Denied, "Git metadata"):
                pub.collect_source(root, root, omit_checkout_metadata=True)

    def test_subdirectory_cannot_enable_checkout_metadata_exception(self):
        (self.source / ".git").mkdir()
        with self.assertRaisesRegex(pub.Denied, "unsupported name"):
            pub.collect_source(self.source, self.root, omit_checkout_metadata=True)

    def test_checkout_git_metadata_directory_is_omitted(self):
        (self.source / ".git").mkdir()
        (self.source / ".git" / "config").write_text("not source content")
        sha, count = self.publish()
        self.assertEqual((sha, count), (A, 1))
        source_paths = [
            entry["path"] for method, route, payload in self.route_calls
            if method == "POST" and route.endswith("/git/trees")
            and isinstance(payload, dict) and "base_tree" not in payload
            for entry in payload["tree"]]
        self.assertEqual(source_paths, ["hello.ores"])

    def test_checkout_git_metadata_symlink_is_rejected(self):
        (self.source / ".git").symlink_to(self.root, target_is_directory=True)
        with self.assertRaisesRegex(pub.Denied, "Git metadata"):
            self.publish()
        self.assertFalse(any(m == "POST" for m, _, _ in self.route_calls))


if __name__ == "__main__":
    unittest.main(verbosity=2)

