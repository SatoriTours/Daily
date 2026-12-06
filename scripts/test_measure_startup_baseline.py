#!/usr/bin/env python3
"""Tests for scripts/measure-startup-baseline.py using a simulated adb (stdlib only).

Every check below is a condition the reviewer requires before a launch may be reported as a cold
start or as a verified navigation.
"""
import json
import os
import subprocess
import sys
import tempfile
import unittest

DEFAULT_SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "measure-startup-baseline.py")

FAKE_ADB = r'''#!/usr/bin/env python3
import json
import os
import sys
import time

args = sys.argv[1:]
if len(args) >= 2 and args[0] == "-s":
    args = args[2:]
joined = " " + " ".join(args) + " "
scenario = json.load(open(os.environ["FAKE_ADB_SCENARIO"]))
state_path = os.environ["FAKE_ADB_STATE"]

DEFAULT_OFFSETS = {
    "app_start": 0, "database_prepare": 320, "runtime_ready": 560,
    "business_view_attached": 820, "first_draw": 2500,
}


def load_state():
    try:
        return json.load(open(state_path))
    except Exception:
        return {"launch": 0, "taps": 0, "pid_index": 0, "launch_ms": {}, "launch_base": {},
                "last_ts": 0, "running": False, "pid": "", "restart_pending": False}


def save_state(state):
    json.dump(state, open(state_path, "w"))


def emit(out, code=0, err=""):
    sys.stdout.write(out)
    sys.stderr.write(err)
    sys.exit(code)


def stage(lines, session, code, timestamp_ms, sequence, stage_name=None, duration=None):
    attributes = {}
    if stage_name is not None:
        attributes["startupStage"] = stage_name
    if duration is not None:
        attributes["durationMs"] = str(duration)
    lines.append(json.dumps({
        "timestampMs": timestamp_ms, "sessionId": session, "sequence": sequence,
        "eventCode": code, "source": "APP", "level": "INFO", "attributes": attributes,
    }))
    return sequence + 1


def sessions_text(state, scenario):
    launch = state["launch"]
    launch_base = state.get("launch_base", {}).get(str(launch)) if launch else None
    now = int(time.time() * 1000)
    specs = scenario.get("session_specs")
    if specs is None:
        specs = [{"id": "session-{launch}", "visible": "after_launch"}]
    lines = []
    sequence = 0
    for spec in specs:
        visible = spec.get("visible", "after_launch")
        if visible == "after_launch" and not launch:
            continue
        session = spec["id"].replace("{launch}", str(launch or 1))
        if visible == "after_launch":
            base = launch_base + spec.get("app_start_offset_ms", 0)
        else:
            base = now + spec.get("app_start_offset_ms", -4000)
        offsets = dict(DEFAULT_OFFSETS)
        offsets.update(spec.get("offsets") or {})
        omit = set(spec.get("omit") or [])
        if "app_start" not in omit:
            sequence = stage(lines, session, "APP_START", base + offsets["app_start"], sequence)
        if "database_prepare" not in omit:
            sequence = stage(lines, session, "OPERATION_END", base + offsets["database_prepare"], sequence,
                            "database_prepare", offsets["database_prepare"])
        if "runtime_ready" not in omit:
            sequence = stage(lines, session, "OPERATION_PROGRESS", base + offsets["runtime_ready"], sequence,
                            "runtime_ready")
        if "business_view_attached" not in omit:
            sequence = stage(lines, session, "OPERATION_PROGRESS", base + offsets["business_view_attached"],
                            sequence, "business_view_attached")
        if "first_draw" not in omit:
            sequence = stage(lines, session, "OPERATION_PROGRESS", base + offsets["first_draw"], sequence,
                            "first_draw")
        state["last_ts"] = max(state.get("last_ts", 0), base + max(offsets.values()))
    return "\n".join(lines) + "\n"


state = load_state()

if "am force-stop" in joined:
    rule = scenario.get("force_stop", {})
    if rule.get("exit", 0) == 0 and not rule.get("keep_running"):
        state["running"] = False
        state["pid"] = ""
        # A process that a service restarts immediately is exactly the HOT case the script must reject.
        state["restart_pending"] = bool(scenario.get("restart_after_stop"))
        save_state(state)
    emit(rule.get("out", ""), rule.get("exit", 0), rule.get("err", ""))

if "pidof" in joined:
    if not state["running"] and state["restart_pending"]:
        state["restart_pending"] = False
        state["running"] = True
        state["pid"] = scenario.get("restart_pid", "999")
    save_state(state)
    emit(state["pid"] + "\n" if state["running"] else "", 0)

if "am start" in joined:
    rule = scenario.get("start", {})
    state["launch"] += 1
    now = int(time.time() * 1000)
    state["launch_ms"][str(state["launch"])] = now
    # Device clock must be monotonic, like the real emulator: a launch never writes events in the past.
    state["launch_base"][str(state["launch"])] = max(now, state.get("last_ts", 0) + 1)
    pids = scenario.get("pids", ["555"])
    index = min(state["pid_index"], len(pids) - 1)
    state["pid_index"] += 1
    state["running"] = True
    state["pid"] = pids[index]
    state["taps"] = 0
    save_state(state)
    emit(rule.get("out", "TotalTime: 4312\nWaitTime: 12\nStatus: ok\n"
                          "Activity: com.dailysatori/.MainActivity\nComplete\n"),
         rule.get("exit", 0), rule.get("err", ""))

if "run-as" in joined and " ls " in joined:
    if scenario.get("ls_exit"):
        emit("", int(scenario["ls_exit"]), scenario.get("ls_err", ""))
    emit(scenario.get("event_files", "00000000000000000001.jsonl\n"), 0)

if "run-as" in joined and " cat " in joined:
    text = sessions_text(state, scenario)
    save_state(state)
    emit(text, 0)

if "uiautomator" in joined:
    emit("UI hierchary dumped to: /sdcard/daily-baseline.xml\n", 0)

if "input tap" in joined:
    state["taps"] += 1
    save_state(state)
    emit("", 0)

if " cat " in joined and "/sdcard/" in joined:
    dumps = scenario.get("dumps", ["<hierarchy></hierarchy>"])
    index = min(state["taps"], len(dumps) - 1)
    emit(dumps[index], 0)

if "pm path" in joined:
    emit("package:/data/app/fake/base.apk\n", 0)

if " pull " in joined:
    open(args[-1], "w").write(scenario.get("pull_content", "artifact"))
    emit("1 file pulled. 0 files skipped.\n", 0)

if "getprop" in joined:
    emit(scenario.get("getprop", "36\n"), 0)

if "dumpsys window" in joined:
    foreground = scenario.get("foreground", "com.dailysatori")
    if isinstance(foreground, list):
        foreground = foreground[min(state["taps"], len(foreground) - 1)]
    emit("  mCurrentFocus=Window{535650b u0 " + foreground + "/" + foreground + ".MainActivity}\n"
         "  mFocusedApp=ActivityRecord{151921656 u0 " + foreground + "/.MainActivity t3781}\n", 0)

if "dumpsys package" in joined:
    emit("    versionName=5.1.69\n", 0)

emit("", 1, "fake adb: unsupported command" + joined + "\n")
'''


def node(desc=None, text=None, clickable=False, focusable=False, selected=None,
         package="com.dailysatori", bounds=(0, 0, 100, 100)):
    attributes = ['package="%s"' % package, 'bounds="[%d,%d][%d,%d]"' % bounds]
    attributes.append('focusable="%s"' % ("true" if focusable else "false"))
    if desc is not None:
        attributes.append('content-desc="%s"' % desc)
    if text is not None:
        attributes.append('text="%s"' % text)
    attributes.append('clickable="%s"' % ("true" if clickable else "false"))
    if selected is not None:
        attributes.append('selected="%s"' % ("true" if selected else "false"))
    return "<node %s />" % " ".join(attributes)


def nav(desc, bounds, selected, clickable=True):
    # The selected tab is focusable but not clickable on the device (Compose selectable), the others are clickable.
    return (node(desc=desc, clickable=clickable, focusable=True, selected=selected, bounds=bounds)
            + node(desc=desc, selected=False, bounds=(bounds[0] + 10, bounds[1] + 20, bounds[0] + 60, bounds[1] + 90)))


def page(target_selected):
    parts = ["<hierarchy>"]
    parts.append(nav("今日", (63, 2200, 301, 2326), not target_selected, clickable=target_selected))
    parts.append(nav("我的，今天还有1项提醒", (778, 2200, 1017, 2326), target_selected))
    if target_selected:
        parts.append(node(text="任务中心", bounds=(63, 500, 1017, 560)))
        parts.append(node(text="账目", bounds=(63, 620, 1017, 680)))
    else:
        parts.append(node(text="今日要闻", bounds=(63, 312, 1017, 374)))
        parts.append(node(text="Android Releases", bounds=(63, 400, 1017, 460)))
    parts.append("</hierarchy>")
    return "".join(parts)


HOME_XML = page(False)
TARGET_XML = page(True)
THIRD_XML = ("<hierarchy>"
             + nav("今日", (63, 2200, 301, 2326), False, clickable=False)
             + nav("我的，今天还有1项提醒", (778, 2200, 1017, 2326), True)
             + node(text="设置", bounds=(63, 500, 1017, 560))
             + "</hierarchy>")
FOREIGN_XML = ("<hierarchy>"
               + node(desc="今日", clickable=True, selected=True, package="other.app", bounds=(63, 2200, 301, 2326))
               + node(desc="我的", clickable=True, selected=False, package="other.app", bounds=(778, 2200, 1017, 2326))
               + node(text="今日要闻", package="other.app", bounds=(63, 312, 1017, 374))
               + "</hierarchy>")
NO_IDENTITY_XML = ("<hierarchy>"
                   + node(desc="今日", clickable=True, bounds=(63, 2200, 301, 2326))
                   + node(desc="我的", clickable=True, bounds=(778, 2200, 1017, 2326))
                   + node(text="今日要闻", bounds=(63, 312, 1017, 374))
                   + "</hierarchy>")


class Harness:
    def __init__(self, scenario, artifact=b"artifact"):
        self.dir = tempfile.mkdtemp(prefix="startup-baseline-test-")
        self.adb = os.path.join(self.dir, "adb")
        with open(self.adb, "w") as handle:
            handle.write(FAKE_ADB)
        os.chmod(self.adb, 0o755)
        self.scenario_path = os.path.join(self.dir, "scenario.json")
        with open(self.scenario_path, "w") as handle:
            json.dump(scenario, handle)
        self.state_path = os.path.join(self.dir, "state.json")
        self.artifact = os.path.join(self.dir, "app.apk")
        with open(self.artifact, "wb") as handle:
            handle.write(artifact)
        self.out = os.path.join(self.dir, "out.json")

    def run(self, *extra, samples=1):
        env = dict(os.environ)
        env.update({
            "ADB": self.adb,
            "FAKE_ADB_SCENARIO": self.scenario_path,
            "FAKE_ADB_STATE": self.state_path,
            "DAILY_DEVICE": "fake-device",
        })
        override = os.environ.get("MEASURE_SCRIPT")
        script = override or DEFAULT_SCRIPT
        command = [sys.executable, script, "--samples", str(samples), "--warmup", "0", "--out", self.out]
        if not override:
            command += ["--stop-timeout", "2", "--start-timeout", "2", "--session-timeout", "2",
                        "--ui-timeout", "2", "--poll", "0.05"]
        return subprocess.run(command + list(extra), capture_output=True, text=True, timeout=300, env=env)

    def report(self):
        with open(self.out) as handle:
            return json.load(handle)


class ColdStartIdentityTest(unittest.TestCase):
    def test_force_stop_failure_invalidates_the_sample(self):
        harness = Harness({"force_stop": {"exit": 1, "err": "Error: force stop failed\n"}})
        result = harness.run()
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("force-stop", (result.stdout + result.stderr).lower())

    def test_process_surviving_force_stop_invalidates_the_sample(self):
        harness = Harness({"restart_after_stop": True})
        result = harness.run()
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("still running", (result.stdout + result.stderr).lower())

    def test_recent_old_session_is_not_accepted_for_a_new_process(self):
        # A complete session from 4 s ago plus a fresh PID is still not this launch.
        harness = Harness({
            "session_specs": [{"id": "old-session", "visible": "always", "app_start_offset_ms": -4000}],
            "pids": ["222"],
        })
        result = harness.run()
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("session", (result.stdout + result.stderr).lower())

    def test_first_launch_without_history_is_accepted(self):
        harness = Harness({"pids": ["333"], "dumps": [HOME_XML]})
        result = harness.run()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = harness.report()
        self.assertEqual(1, report["measured_samples"])
        self.assertEqual(0, report["samples"][0]["pre_launch_sessions"])
        self.assertEqual(4312, report["summary"]["system_total_ms"]["median"])

    def test_each_sample_uses_its_own_new_session(self):
        harness = Harness({"pids": ["555", "666"]})
        result = harness.run(samples=2)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = harness.report()
        self.assertEqual(2, report["measured_samples"])
        sessions = [sample["session_id"] for sample in report["samples"]]
        self.assertEqual(2, len(set(sessions)), sessions)

    def test_two_new_sessions_are_ambiguous(self):
        harness = Harness({
            "session_specs": [
                {"id": "session-a-{launch}", "visible": "after_launch"},
                {"id": "session-b-{launch}", "visible": "after_launch"},
            ],
        })
        result = harness.run()
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("ambiguous", (result.stdout + result.stderr).lower())

    def test_adb_error_is_not_treated_as_missing_history(self):
        harness = Harness({"ls_exit": 2, "ls_err": "run-as: package not debuggable\n"})
        result = harness.run()
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("list diagnostics events", result.stdout + result.stderr)

    def test_warm_launch_with_zero_total_time_is_invalid(self):
        harness = Harness({"start": {"out": "TotalTime: 0\nWaitTime: 3\nComplete\n"}})
        result = harness.run()
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("warm launch", (result.stdout + result.stderr).lower())

    def test_apk_hash_mismatch_fails_before_measuring(self):
        harness = Harness({"pull_content": "installed-apk"}, artifact=b"local-artifact")
        result = harness.run("--apk", harness.artifact)
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("sha256", (result.stdout + result.stderr).lower())
        self.assertFalse(os.path.exists(harness.state_path) and json.load(open(harness.state_path))["launch"] > 0,
                         "no launch may happen when the installed APK does not match the artifact")

    def test_missing_boundary_is_an_invalid_sample_not_a_filtered_one(self):
        harness = Harness({"session_specs": [{"id": "session-{launch}", "visible": "after_launch",
                                             "omit": ["first_draw"]}]})
        result = harness.run()
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("first_draw", result.stdout + result.stderr)


class NavigationIdentityTest(unittest.TestCase):
    def test_overlapping_sibling_is_not_the_selected_tab(self):
        overlay = node(clickable=True, focusable=True, selected=False, bounds=(850, 2240, 920, 2310))
        target = TARGET_XML.replace("</hierarchy>", overlay + "</hierarchy>")
        harness = Harness({"dumps": [HOME_XML, target, HOME_XML]})
        result = harness.run("--interactive-check")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(harness.report()["interactive"]["verified"])

    def test_foreign_package_is_rejected(self):
        harness = Harness({
            "dumps": [FOREIGN_XML],
            "foreground": "other.app",
        })
        result = harness.run("--interactive-check")
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("do not belong to com.dailysatori", result.stdout + result.stderr)

    def test_static_same_package_tree_is_rejected(self):
        harness = Harness({"dumps": [HOME_XML]})
        result = harness.run("--interactive-check")
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("target page state was not reached", result.stdout + result.stderr)

    def test_returning_to_a_non_home_state_is_rejected(self):
        harness = Harness({"dumps": [HOME_XML, TARGET_XML, THIRD_XML]})
        result = harness.run("--interactive-check")
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("home page state was not reached", result.stdout + result.stderr)

    def test_missing_identity_capability_is_unverifiable_not_success(self):
        harness = Harness({"dumps": [NO_IDENTITY_XML]})
        result = harness.run("--interactive-check")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = harness.report()
        self.assertEqual(1, report["measured_samples"])
        interactive = report["interactive"]
        self.assertFalse(interactive["verified"])
        self.assertEqual("unverifiable", interactive["status"])
        self.assertTrue(interactive["reasons"])
        self.assertIn("unverifiable", (result.stdout + result.stderr).lower())

    def test_happy_path_reports_only_validated_samples(self):
        harness = Harness({
            "pids": ["555"],
            "dumps": [HOME_XML, TARGET_XML, HOME_XML],
            "pull_content": "artifact",
        })
        result = harness.run("--interactive-check", "--apk", harness.artifact)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = harness.report()
        self.assertEqual(1, report["measured_samples"])
        sample = report["samples"][0]
        self.assertEqual("verified", sample["interaction_status"])
        self.assertEqual("home -> target -> home", sample["interaction_states"])
        self.assertTrue(sample["restored_home"])
        summary = report["summary"]
        for key in ("system_total_ms", "ready_ms", "business_attached_ms", "business_frame_ms"):
            self.assertIsNotNone(summary[key], key)
        self.assertEqual(560, summary["ready_ms"]["median"])
        self.assertEqual(820, summary["business_attached_ms"]["median"])
        self.assertEqual(2500, summary["business_frame_ms"]["median"])
        interactive = report["interactive"]
        self.assertTrue(interactive["verified"])
        self.assertEqual("verified", interactive["status"])
        self.assertIsNotNone(interactive["interactive_upper_bound_ms"])
        self.assertIsNotNone(interactive["home_nav_upper_bound_ms"])


if __name__ == "__main__":
    unittest.main()
