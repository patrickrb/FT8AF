"""Execute the real release selectors offline; no credentials or publishers.

Expected routing is defined independently of the shell under test. In
particular a production-looking ref must not turn an unsupported event into
a release, and main must remain a prerelease even with existing production tags, and the
retired staging branch must not release at all.
"""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import textwrap
import unittest


ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = {name: (ROOT / f".github/workflows/{name}.yml").read_text()
             for name in ("android", "desktop")}
EVENTS = ("push", "pull_request", "workflow_dispatch", "release", "schedule",
          "workflow_run", "pull_request_target")
REFS = ("refs/heads/dev", "refs/heads/staging", "refs/heads/main",
        "refs/heads/main-extra", "refs/heads/staging-extra", "refs/heads/fix/example",
        "refs/pull/12/merge", "refs/tags/android-v2.7.1", "refs/tags/desktop-v2.7.1",
        "refs/tags/android-dev.81", "refs/tags/desktop-dev.81")


def script(platform, step_id):
    step = WORKFLOWS[platform].split(f"        id: {step_id}\n", 1)[1]
    run = step.split("        run: |\n", 1)[1].split("\n      - name:", 1)[0]
    return textwrap.dedent(re.split(r"\n  \S", run, maxsplit=1)[0])


# Every Play upload attempt in android.yml, in the order the job runs them.
PLAY_ATTEMPTS = ("play_publish", "play_publish_retry", "play_publish_retry2", "play_publish_retry3")
PLAY_GATE = "steps.tag.outputs.should_release == 'true' && steps.tag.outputs.play_track != ''"


def android_step(marker):
    """The text of the android.yml step that contains `marker`, up to the next step."""
    return WORKFLOWS["android"].split(marker, 1)[1].split("\n      - name:", 1)[0]


def step_condition(step):
    return re.search(r"^        if: (.+)$", step, re.MULTILINE).group(1)


def publisher_inputs(step):
    inputs = {}
    for line in step.split("        with:\n", 1)[1].splitlines():
        match = re.match(r"          (\w+): (.+)$", line)
        if match:
            inputs[match.group(1)] = match.group(2)
    return inputs


def holds(expression, outcomes, tag):
    """Evaluate a workflow `if:` / `${{ }}` expression over step outcomes.

    Only the operators these steps use are understood (==, !=, &&, ||,
    parentheses and quoted strings); anything else fails the test rather
    than being guessed at. A step that did not run reads as 'skipped', as
    it does on GitHub.
    """
    text = re.sub(r"steps\.tag\.outputs\.(\w+)", lambda m: repr(tag[m.group(1)]), expression)
    text = re.sub(r"steps\.(\w+)\.outcome", lambda m: repr(outcomes.get(m.group(1), "skipped")), text)
    text = text.replace("&&", " and ").replace("||", " or ")
    if not re.fullmatch(r"(?:'[\w-]*'|==|!=|and|or|[()\s])+", text):
        raise AssertionError(f"unsupported workflow expression: {expression}")
    return eval(text, {"__builtins__": {}})  # noqa: S307 - whitelisted above


def run_play_publish(flag_play_wants, transient_failures=(), track="internal"):
    """Walk the publish steps the way the job would, against a model of Play.

    Play accepts an attempt only when its changesNotSentForReview value is the
    one it wants that day, and the attempt is not one of the (0-based)
    `transient_failures`, e.g. an edit that expired mid-upload.
    """
    tag = {"should_release": "true", "play_track": track}
    outcomes, ran = {}, []
    for index, step_id in enumerate(PLAY_ATTEMPTS):
        step = android_step(f"        id: {step_id}\n")
        if not holds(step_condition(step), outcomes, tag):
            continue
        ran.append(step_id)
        accepted = (publisher_inputs(step)["changesNotSentForReview"] == flag_play_wants
                    and index not in transient_failures)
        outcomes[step_id] = "success" if accepted else "failure"
    summary = android_step("      - name: Release summary\n")
    play_outcome = re.search(r"PLAY_OUTCOME: \$\{\{ (.+) \}\}", summary).group(1)
    return {
        "ran": ran,
        "published": "success" in outcomes.values(),
        "noted_unsent": holds(step_condition(android_step("      - name: Note the review-flag retry\n")), outcomes, tag),
        "warned": holds(step_condition(android_step("      - name: Warn if Play publish failed\n")), outcomes, tag),
        "summary": holds(play_outcome, outcomes, tag),
    }


class ReleasePolicyTest(unittest.TestCase):
    def run_script(self, platform, step_id, event, ref, tagged=True, **extra):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            subprocess.run(["git", "init", "-q", tmp], check=True)
            if tagged:
                tree = subprocess.check_output(["git", "mktree"], cwd=tmp, input=b"").strip().decode()
                for tag in ("desktop-v1.4.9", "desktop-v1.4.10", "android-v1.4.10"):
                    subprocess.run(["git", "update-ref", "refs/tags/" + tag, tree], cwd=tmp, check=True)
            scripts = root / ".github/scripts"
            scripts.mkdir(parents=True)
            shutil.copy2(ROOT / ".github/scripts/android-next-version.sh", scripts)
            env = dict(os.environ, GITHUB_EVENT_NAME=event, GITHUB_REF=ref,
                       GITHUB_REF_NAME=ref.rsplit("/", 1)[-1], GITHUB_RUN_NUMBER="81",
                       GITHUB_OUTPUT=str(root / "outputs"), ANDROID_CHANGED="true",
                       PREV_TAG="android-v1.4.10", PREV_VERSION="1.4.10",
                       CAND_FOUND="false", CAND_TAG="", CAND_VERSION="",
                       BUMP="patch", BUMP_SOURCE="fallback", CHANGED="false")
            env.update(extra)
            result = subprocess.run(["bash", "-c", script(platform, step_id)], cwd=tmp,
                                    env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            return dict(line.split("=", 1) for line in (root / "outputs").read_text().splitlines())

    def android_release(self, event, ref, **extra):
        lane = self.run_script("android", "lane", event, ref)["lane"]
        return self.run_script("android", "tag", event, ref, LANE=lane, **extra)

    def test_android_event_ref_truth_table(self):
        for event in EVENTS:
            for ref in REFS:
                with self.subTest(event=event, ref=ref):
                    result = self.android_release(event, ref)
                    internal = event == "push" and ref == "refs/heads/main"
                    production = event in ("push", "workflow_dispatch") and ref == "refs/tags/android-v2.7.1"
                    self.assertEqual(result["should_release"], str(internal or production).lower())
                    self.assertEqual(result["is_prerelease"], str(internal).lower())
                    self.assertEqual(result["play_track"], "internal" if internal else "production" if production else "")
                    self.assertEqual(result["release_tag"], "android-dev.81" if internal else "android-v2.7.1" if production else "")
                    self.assertEqual(result["version_name"], "1.4.11-dev.81" if internal else "2.7.1" if production else "")

    def test_desktop_event_ref_truth_table(self):
        for event in EVENTS:
            for ref in REFS:
                with self.subTest(event=event, ref=ref):
                    result = self.run_script("desktop", "tag", event, ref)
                    internal = event == "push" and ref == "refs/heads/main"
                    production = event == "push" and ref == "refs/tags/desktop-v2.7.1"
                    self.assertEqual(result["should_release"], str(internal or production).lower())
                    self.assertEqual(result["is_prerelease"], str(internal).lower())
                    self.assertEqual(result["release_tag"], "desktop-dev.81" if internal else "desktop-v2.7.1" if production else "")
                    self.assertEqual(result["app_version"], "1.4.11-81" if internal else "2.7.1" if production else "")

    def test_internal_builds_without_production_tag_history(self):
        for branch in ("main",):
            with self.subTest(branch=branch):
                result = self.run_script("desktop", "tag", "push", f"refs/heads/{branch}", tagged=False)
                self.assertEqual(result["release_tag"], "desktop-dev.81")
                self.assertEqual(result["version_name"], "0.1.0-dev.81")
                self.assertEqual(result["app_version"], "0.1.1-81")
                self.assertEqual(result["is_prerelease"], "true")

    def test_android_rerun_reuses_its_release_without_production_tag_or_extra_bump(self):
        for branch in ("main",):
            with self.subTest(branch=branch):
                result = self.android_release("push", f"refs/heads/{branch}", CAND_FOUND="true",
                                              CAND_TAG="android-dev.79", CAND_VERSION="2.6.3", BUMP="major")
                self.assertEqual(result["release_tag"], "android-dev.81")
                self.assertEqual(result["version_name"], "2.6.3-dev.81")
                self.assertEqual(result["version_source"], "reused from android-dev.79 (re-run)")
                self.assertEqual(result["play_track"], "internal")
                self.assertEqual(result["is_prerelease"], "true")

    def test_android_no_app_changes_never_cuts_branch_release(self):
        for branch in ("main",):
            with self.subTest(branch=branch):
                result = self.android_release("push", f"refs/heads/{branch}", ANDROID_CHANGED="false")
                self.assertEqual(result["should_release"], "false")
                self.assertEqual(result["release_tag"], "")
                self.assertEqual(result["play_track"], "")

    def test_detection_builds_publishing_pushes_and_path_filters_ci(self):
        for platform in WORKFLOWS:
            for ref in ("refs/heads/main", f"refs/tags/{platform}-v2.7.1"):
                with self.subTest(platform=platform, ref=ref):
                    self.assertEqual(self.run_script(platform, "decide", "push", ref)["run"], "true")
            for event, ref in (("push", "refs/heads/dev"), ("pull_request", "refs/pull/12/merge")):
                for changed in ("true", "false"):
                    with self.subTest(platform=platform, event=event, changed=changed):
                        self.assertEqual(self.run_script(platform, "decide", event, ref, CHANGED=changed)["run"], changed)

    def test_publishers_consume_selected_prerelease_and_play_track(self):
        # Pin the contract between selectors and BOTH Play upload attempts;
        # safe selector output alone is insufficient if a publisher ignores it.
        android = WORKFLOWS["android"]
        self.assertIn("prerelease: ${{ steps.tag.outputs.is_prerelease == 'true' }}", android)
        for step_id in PLAY_ATTEMPTS:
            publisher = android.split(f"        id: {step_id}\n", 1)[1].split("\n      - name:", 1)[0]
            self.assertIn("if: steps.tag.outputs.should_release == 'true' && steps.tag.outputs.play_track != ''", publisher)
            self.assertIn("track: ${{ steps.tag.outputs.play_track }}", publisher)
            self.assertIn("releaseName: ${{ steps.tag.outputs.release_tag }}", publisher)
        self.assertEqual(android.count("uses: r0adkll/upload-google-play@"), len(PLAY_ATTEMPTS),
                         "a Play upload step is missing from PLAY_ATTEMPTS, so nothing here checks it")
        desktop = WORKFLOWS["desktop"].split("      - name: Build & publish release bundles\n", 1)[1].split("\n  coverage:", 1)[0]
        self.assertIn("needs.version.outputs.should_release == 'true'", desktop)
        self.assertIn("tagName: ${{ needs.version.outputs.release_tag }}", desktop)
        self.assertIn("prerelease: ${{ needs.version.outputs.is_prerelease == 'true' }}", desktop)

    def test_play_attempts_alternate_the_review_flag_and_only_follow_failures(self):
        steps = [android_step(f"        id: {step_id}\n") for step_id in PLAY_ATTEMPTS]
        self.assertEqual([publisher_inputs(step)["changesNotSentForReview"] for step in steps],
                         ["false", "true", "false", "true"])
        for index, step in enumerate(steps):
            with self.subTest(step=PLAY_ATTEMPTS[index]):
                # A failed upload must never fail the job: the next attempt, the
                # warning and the summary all still have to run.
                self.assertIn("        continue-on-error: true\n", step)
                earlier = "".join(f" && steps.{step_id}.outcome == 'failure'" for step_id in PLAY_ATTEMPTS[:index])
                self.assertEqual(step_condition(step), PLAY_GATE + earlier)
                # Same bundle, mapping, track, release name and notes each time.
                inputs = publisher_inputs(step)
                del inputs["changesNotSentForReview"]
                first = publisher_inputs(steps[0])
                del first["changesNotSentForReview"]
                self.assertEqual(inputs, first)
        # `conclusion` is 'success' for a continue-on-error step that failed;
        # only `outcome` says what the upload did.
        self.assertNotRegex(WORKFLOWS["android"], r"steps\.play_publish\w*\.conclusion")

    def test_play_publish_goes_through_on_the_first_attempt_when_nothing_fails(self):
        result = run_play_publish(flag_play_wants="false")
        self.assertEqual(result["ran"], ["play_publish"])
        self.assertEqual(result, dict(result, published=True, noted_unsent=False, warned=False, summary="success"))

    def test_play_publish_survives_the_review_flag_flip(self):
        result = run_play_publish(flag_play_wants="true")
        self.assertEqual(result["ran"], ["play_publish", "play_publish_retry"])
        # Landed with changesNotSentForReview=true: someone has to send it for review.
        self.assertEqual(result, dict(result, published=True, noted_unsent=True, warned=False, summary="success"))

    def test_one_transient_failure_does_not_lose_the_release(self):
        # android-dev.1573: Play wanted `false`, and the only attempt carrying it
        # died on an expired edit. One retry was not enough.
        for flag in ("false", "true"):
            for failed in range(len(PLAY_ATTEMPTS) - 1):
                with self.subTest(flag_play_wants=flag, transient_failure_on_attempt=failed + 1):
                    result = run_play_publish(flag_play_wants=flag, transient_failures=(failed,))
                    self.assertTrue(result["published"])
                    self.assertFalse(result["warned"])
                    self.assertEqual(result["summary"], "success")
                    self.assertEqual(result["noted_unsent"], flag == "true")
        expired_edit = run_play_publish(flag_play_wants="false", transient_failures=(0,))
        self.assertEqual(expired_edit["ran"], ["play_publish", "play_publish_retry", "play_publish_retry2"])

    def test_a_publish_that_never_lands_warns_and_reports_failure(self):
        for flag in ("false", "true"):
            with self.subTest(flag_play_wants=flag):
                result = run_play_publish(flag_play_wants=flag, transient_failures=range(len(PLAY_ATTEMPTS)))
                self.assertEqual(result["ran"], list(PLAY_ATTEMPTS))
                self.assertEqual(result, dict(result, published=False, noted_unsent=False, warned=True, summary="failure"))

    def test_a_build_with_no_play_track_uploads_nothing_and_does_not_warn(self):
        result = run_play_publish(flag_play_wants="false", track="")
        self.assertEqual(result["ran"], [])
        self.assertFalse(result["warned"])
        self.assertFalse(result["noted_unsent"])

    def test_discord_branch_notifications_do_not_announce_production(self):
        workflow = (ROOT / ".github/workflows/discord-merge-notify.yml").read_text()
        notify = textwrap.dedent(workflow.split("        run: |\n", 1)[1])
        for branch in ("main", "dev"):
            with self.subTest(branch=branch), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                curl = root / "curl"
                curl.write_text('#!/bin/sh\nwhile [ "$1" != "-d" ]; do shift; done\nprintf "%s" "$2" > payload.json\n')
                curl.chmod(0o755)
                env = dict(os.environ, PATH=tmp + os.pathsep + os.environ["PATH"],
                           BRANCH=branch, WEBHOOK_URL="https://example.invalid/unused",
                           SHA="0123456789", COMMIT_MSG="Internal candidate", AUTHOR="Fixture",
                           COMMIT_URL="https://example.invalid/commit", COMPARE_URL="https://example.invalid/compare",
                           REPO="patrickrb/FT8AF")
                result = subprocess.run(["bash", "-c", notify], env=env, cwd=tmp,
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                embed = json.loads((root / "payload.json").read_text())["embeds"][0]
                self.assertEqual(embed["color"], 15105570 if branch == "dev" else 3447003)
                self.assertTrue(embed["title"].startswith("🔧" if branch == "dev" else "📦"))


if __name__ == "__main__":
    unittest.main()
