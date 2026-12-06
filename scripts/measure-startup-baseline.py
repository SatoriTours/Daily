#!/usr/bin/env python3
"""Cold-start and interactivity baseline for the Daily Satori debug build (shared emulator).

Per launch it records independent boundaries (milliseconds):

  system_total_ms       `am start -W` TotalTime: process start to the first frame, measured by the system
  ready_ms              APP_START -> runtime_ready (database and business runtime prepared)
  business_attached_ms  APP_START -> startupStage business_view_attached
  business_frame_ms     APP_START -> startupStage first_draw (first frame of the real business UI)

Startup identity (the diagnostics log has no PID field):
  * every sample starts by force-stopping and waiting until no process of the package exists,
  * the session IDs present **before** the launch are read and used as an exclusion set,
  * the device-clock upper bound of the pre-launch snapshot is recorded,
  * after the launch exactly one **new** session may appear, its APP_START must be later than that
    device-clock bound, its boundaries must be complete and stable across two consecutive reads,
    and the process must stay the same PID.
  Ambiguous linkage (two new sessions, an old session, a changed packet) invalidates the sample; the
  strength limit is explicit: without a PID or launch token in the events the link is the exclusion
  set + device-clock ordering + a single new session + a stable process.

With --interactive-check it verifies the page transition and records **automation upper bounds**
(they include uiautomator dump and tap cost and are not product latency):

  home_nav_upper_bound_ms     launch -> the home page state (今日 tab selected, 今日要闻 visible)
  interactive_upper_bound_ms  launch -> the target page state (我的 tab selected, 任务中心/账目 visible)

Navigation identity: the focused window must belong to the package, the UI nodes carrying text or
descriptions must belong to the package, the selected tab must switch, the page markers must change,
the dump after the tap must differ from the dump before it, and tapping 今日 must restore the home
state. A same-package static tree, an ineffective tap, a foreign package or a non-home return is a
failure. When the dump exposes neither package nor selected state the interaction is reported as
"unverifiable" instead of success (the timing part stays valid).

Any failed check invalidates the sample: it is reported with its reason, excluded from statistics and
the run exits non-zero. Nothing falls back to a previous value.

Usage:
  scripts/measure-startup-baseline.py --samples 5 --warmup 1 [--interactive-check]
      [--apk app/build/outputs/apk/debug/app-debug.apk] [--out FILE]
Tests: scripts/test_measure_startup_baseline.py (simulated adb, stdlib only).
"""
import argparse
import hashlib
import json
import os
import re
import statistics
import subprocess
import sys
import time
import xml.etree.ElementTree as ElementTree

DEVICE = os.environ.get("DAILY_DEVICE", "192.168.2.138:5556")
ADB = os.environ.get("ADB", "/home/jimxl/Android/Sdk/platform-tools/adb")
PACKAGE = "com.dailysatori"
ACTIVITY = PACKAGE + "/.MainActivity"
EVENTS_DIR = "no_backup/diagnostics/events"
UI_DUMP_PATH = "/sdcard/daily-startup-baseline.xml"
HOME_NAV = "今日"
HOME_MARKER = "今日要闻"
TARGET_NAV_PREFIX = "我的"
TARGET_MARKERS = ("任务中心", "账目")
REQUIRED_METRICS = ("system_total_ms", "ready_ms", "business_attached_ms", "business_frame_ms")
APP_BOUNDARIES = {
    "ready_ms": "runtime_ready",
    "business_attached_ms": "business_view_attached",
    "business_frame_ms": "first_draw",
}


class InvalidSample(Exception):
    """This launch cannot produce a trustworthy number."""


class Unverifiable(Exception):
    """The device cannot prove this observation (reported instead of claiming success)."""


def adb(*args, timeout=180):
    return subprocess.run([ADB, "-s", DEVICE, *args], capture_output=True, text=True, timeout=timeout)


def adb_ok(*args, what, timeout=180):
    result = adb(*args, timeout=timeout)
    if result.returncode != 0:
        raise InvalidSample("%s failed (exit %d): %s" % (
            what, result.returncode, (result.stderr or result.stdout).strip()))
    return result.stdout


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def installed_apk_hash():
    listing = adb("shell", "pm", "path", PACKAGE)
    if listing.returncode != 0 or "package:" not in listing.stdout:
        return None
    remote = listing.stdout.strip().splitlines()[0].removeprefix("package:")
    local = "/tmp/daily-startup-baseline-installed.apk"
    if adb("pull", remote, local).returncode != 0:
        return None
    return sha256(local)


def pids():
    result = adb("shell", "pidof", PACKAGE)
    if result.returncode != 0:
        return []
    return [pid for pid in result.stdout.split() if pid]


def wait_for(produce, timeout, reason, poll):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = produce()
        if value:
            return value
        time.sleep(poll)
    raise InvalidSample(reason)


def elapsed_ms(started_at_wall_ms):
    return int(round(time.time() * 1000 - started_at_wall_ms))


def read_sessions():
    """All sessions currently in the diagnostics log, or an error (never silently empty on failure)."""
    listing = adb_ok("shell", "run-as", PACKAGE, "ls", EVENTS_DIR, what="list diagnostics events")
    segments = sorted(name for name in listing.split() if name.endswith(".jsonl"))[-3:]
    sessions = {}
    for segment in segments:
        text = adb_ok("shell", "run-as", PACKAGE, "cat", EVENTS_DIR + "/" + segment,
                      what="read diagnostics events")
        for line in text.splitlines():
            line = line.strip()
            if not line.startswith("{"):
                continue
            try:
                record = json.loads(line)
            except json.JSONDecodeError:
                continue
            session = record.get("sessionId")
            if session:
                sessions.setdefault(session, []).append(record)
    return sessions


def session_start_ms(records):
    starts = [int(record.get("timestampMs", 0)) for record in records if record.get("eventCode") == "APP_START"]
    return min(starts) if starts else None


def device_clock_bound(sessions):
    return max((int(record.get("timestampMs", 0)) for records in sessions.values() for record in records),
               default=0)


def new_session(sessions, exclusion, device_bound):
    """The single session that appeared after this launch, or None while it is not written yet."""
    fresh = {session: records for session, records in sessions.items() if session not in exclusion}
    if len(fresh) > 1:
        raise InvalidSample("ambiguous: " + str(len(fresh)) + " new diagnostic sessions appeared ("
                            + ", ".join(sorted(fresh)) + "); the launch cannot be attributed")
    if not fresh:
        return None
    session, records = next(iter(fresh.items()))
    started = session_start_ms(records)
    if started is None:
        return None
    if started <= device_bound:
        raise InvalidSample("session " + session + " starts at " + str(started) +
                            ", not after the pre-launch device-clock bound " + str(device_bound))
    return session, records


def app_boundaries(records):
    started = session_start_ms(records)
    if started is None:
        raise InvalidSample("the launch session has no APP_START record")
    ordered = sorted(records, key=lambda record: (int(record.get("timestampMs", 0)), int(record.get("sequence", 0))))
    metrics, stages = {}, {}
    for record in ordered:
        attributes = record.get("attributes") or {}
        stage = attributes.get("startupStage")
        if stage is None:
            continue
        timestamp = int(record.get("timestampMs", 0))
        if stage == "runtime_ready":
            metrics.setdefault("ready_ms", timestamp - started)
        elif stage == "business_view_attached":
            metrics.setdefault("business_attached_ms", timestamp - started)
        elif stage == "first_draw":
            metrics.setdefault("business_frame_ms", timestamp - started)
        if record.get("eventCode") == "OPERATION_END" and stage != "runtime_ready":
            duration = attributes.get("durationMs")
            if duration is not None:
                stages[stage] = int(duration)
    missing = [APP_BOUNDARIES[key] for key in ("ready_ms", "business_attached_ms", "business_frame_ms")
               if key not in metrics]
    if missing:
        raise InvalidSample("the launch session is missing app boundaries: " + ", ".join(missing))
    for key, stage in APP_BOUNDARIES.items():
        if metrics[key] <= 0:
            raise InvalidSample("app boundary " + stage + " is not after APP_START")
    if not metrics["ready_ms"] <= metrics["business_attached_ms"] <= metrics["business_frame_ms"]:
        raise InvalidSample("app boundaries are out of order: " + str(metrics))
    return metrics, stages


# ---------------------------------------------------------------- UI identity


def parse_ui(xml_text):
    try:
        root = ElementTree.fromstring(xml_text)
    except ElementTree.ParseError:
        return []
    return list(root.iter("node"))


def bounds_of(node):
    match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds") or "")
    if not match:
        return None
    return tuple(int(value) for value in match.groups())


def contains(box, point):
    return box[0] <= point[0] <= box[2] and box[1] <= point[1] <= box[3]


def center_of(node):
    box = bounds_of(node)
    if box is None:
        return None
    return ((box[0] + box[2]) // 2, (box[1] + box[3]) // 2)


def clickable_container(nodes, target):
    point = center_of(target)
    if point is None:
        return None
    containers = [node for node in nodes
                  if node.get("clickable") == "true" and bounds_of(node) and contains(bounds_of(node), point)]
    if not containers:
        return None
    return min(containers, key=lambda node: (bounds_of(node)[2] - bounds_of(node)[0]) *
               (bounds_of(node)[3] - bounds_of(node)[1]))


def ui_dump():
    adb_ok("shell", "uiautomator", "dump", UI_DUMP_PATH, what="uiautomator dump")
    return adb_ok("shell", "cat", UI_DUMP_PATH, what="read uiautomator dump")


def tap(node, what):
    point = center_of(node)
    if point is None:
        raise InvalidSample("no tappable bounds for " + what)
    adb_ok("shell", "input", "tap", str(point[0]), str(point[1]), what=what)


def foreground_package():
    output = adb_ok("shell", "dumpsys", "window", what="read the focused window")
    match = re.search(r"mCurrentFocus=Window\{[^}]*?\s([A-Za-z0-9_.]+)/", output)
    return match.group(1) if match else None


def nav_control(nodes, prefix):
    """The selectable tab container for [prefix]; Compose exposes selected=... on it, not on the label."""
    label = next((node for node in nodes if (node.get("content-desc") or "") == prefix), None)
    if label is None:
        label = next((node for node in nodes if (node.get("content-desc") or "").startswith(prefix)), None)
    if label is None:
        return None
    point = center_of(label)
    if point is None:
        return None
    # In landscape a content button can overlap the tab icon without owning it.
    owners = [node for node in nodes if label in node.iter("node")]
    candidates = [node for node in owners
                  if "selected" in node.attrib
                  and (node.get("clickable") == "true" or node.get("focusable") == "true")
                  and bounds_of(node) and contains(bounds_of(node), point)]
    if not candidates:
        return clickable_container(owners, label)
    return min(candidates, key=lambda node: (bounds_of(node)[2] - bounds_of(node)[0]) *
               (bounds_of(node)[3] - bounds_of(node)[1]))


def nodes_in_package(nodes):
    values = set()
    for node in nodes:
        if node.get("package") != PACKAGE:
            return None
        for attribute in ("text", "content-desc"):
            value = node.get(attribute)
            if value:
                values.add(value)
    return values


def supports_identity(nodes):
    return any(node.get("package") for node in nodes) and any("selected" in node.attrib for node in nodes)


def page_state(nodes, foreground):
    """home / target / foreign / unknown — identity needs the package, the focused window and the tab state."""
    labels = nodes_in_package(nodes)
    if labels is None or foreground != PACKAGE:
        return "foreign"
    home_nav = nav_control(nodes, HOME_NAV)
    target_nav = nav_control(nodes, TARGET_NAV_PREFIX)
    if home_nav is None or target_nav is None:
        return "no-nav"
    home_selected = home_nav.get("selected") == "true"
    target_selected = target_nav.get("selected") == "true"
    target_markers = all(marker in labels for marker in TARGET_MARKERS)
    home_marker = HOME_MARKER in labels
    if home_selected and not target_selected and home_marker and not target_markers:
        return "home"
    if target_selected and not home_selected and target_markers and not home_marker:
        return "target"
    return "unknown"


def signature_of(nodes):
    """Stable fingerprint of one dump; used to prove that a tap really changed the screen."""
    return tuple(sorted(
        (
            node.get("package") or "",
            node.get("text") or "",
            node.get("content-desc") or "",
            node.get("selected") or "",
            node.get("bounds") or "",
        )
        for node in nodes
    ))


def read_page(poll, timeout, expected, reject_signatures):
    """Fresh dump until [expected] state with a signature not seen before, or a typed failure."""
    deadline = time.time() + timeout
    last_state = None
    while time.time() < deadline:
        nodes = parse_ui(ui_dump())
        if not supports_identity(nodes):
            raise Unverifiable("uiautomator dumps expose neither package nor selected state; "
                               "page identity is not provable on this build")
        state = page_state(nodes, foreground_package())
        last_state = state
        if state == "foreign":
            raise InvalidSample("the focused window or UI nodes do not belong to " + PACKAGE)
        if state == expected and signature_of(nodes) not in reject_signatures:
            return nodes, state
        time.sleep(poll)
    raise InvalidSample("the " + expected + " page state was not reached (last state: " + str(last_state) + ")")


def verify_interaction(started_at_wall_ms, poll, timeout):
    home_nodes, _ = read_page(poll, timeout, "home", frozenset())
    home_at = elapsed_ms(started_at_wall_ms)
    home_signature = signature_of(home_nodes)
    target_control = nav_control(home_nodes, TARGET_NAV_PREFIX)
    if target_control is None:
        raise InvalidSample("the home screen exposes no tappable " + TARGET_NAV_PREFIX + " navigation control")
    tap(target_control, "tap " + TARGET_NAV_PREFIX + " navigation")

    target_nodes, _ = read_page(poll, timeout, "target", frozenset({home_signature}))
    interactive_at = elapsed_ms(started_at_wall_ms)
    target_signature = signature_of(target_nodes)
    home_control = nav_control(target_nodes, HOME_NAV)
    if home_control is None:
        raise InvalidSample("the target page exposes no tappable " + HOME_NAV + " navigation control")
    tap(home_control, "tap " + HOME_NAV + " navigation")

    read_page(poll, timeout, "home", frozenset({target_signature}))
    return {
        "interaction_status": "verified",
        "interaction_states": "home -> target -> home",
        "verified_target": "task-center markers: " + " + ".join(TARGET_MARKERS),
        "home_nav_upper_bound_ms": home_at,
        "interactive_upper_bound_ms": interactive_at,
        "restored_home": True,
    }


# ---------------------------------------------------------------- sampling


def launch_sample(exclusion, device_bound, interactive, timeouts):
    previous = pids()
    stopped = adb("shell", "am", "force-stop", PACKAGE)
    if stopped.returncode != 0:
        raise InvalidSample("force-stop failed (exit " + str(stopped.returncode) + "): "
                            + (stopped.stderr or stopped.stdout).strip())
    if "error" in (stopped.stdout + stopped.stderr).lower():
        raise InvalidSample("force-stop reported an error: " + (stopped.stdout + stopped.stderr).strip())
    if pids():
        wait_for(lambda: not pids(), timeouts["stop"],
                 PACKAGE + " is still running after force-stop; this would not be a cold start",
                 timeouts["poll"])

    started_at_wall_ms = time.time() * 1000  # instrumentation clock for the automation upper bounds only
    started = adb("shell", "am", "start", "-W", "-n", ACTIVITY)
    if started.returncode != 0:
        raise InvalidSample("am start failed (exit " + str(started.returncode) + "): "
                            + (started.stderr or started.stdout).strip())
    if "Complete" not in started.stdout:
        raise InvalidSample("am start did not complete: " + started.stdout.strip())
    match = re.search(r"TotalTime:\s*(\d+)", started.stdout)
    if match is None:
        raise InvalidSample("am start reported no TotalTime: " + started.stdout.strip())
    if int(match.group(1)) <= 0:
        raise InvalidSample("am start reported TotalTime=" + match.group(1) +
                            ", which is a warm launch rather than a cold start")
    new_pids = wait_for(lambda: [pid for pid in pids() if pid not in previous], timeouts["start"],
                        "no new " + PACKAGE + " process appeared after am start", timeouts["poll"])
    new_pid = new_pids[0]

    deadline = time.time() + timeouts["session"]
    session, metrics, stages, pending, signature = None, None, None, None, None
    while time.time() < deadline:
        identity = new_session(read_sessions(), exclusion, device_bound)
        if identity is None:
            pending = "no new launch session appeared in the diagnostics log"
            time.sleep(timeouts["poll"])
            continue
        session, records = identity
        try:
            candidate_metrics, candidate_stages = app_boundaries(records)
        except InvalidSample as not_yet:
            pending = str(not_yet)
            time.sleep(timeouts["poll"])
            continue
        current = (session, json.dumps(candidate_metrics, sort_keys=True), json.dumps(candidate_stages, sort_keys=True))
        if current != signature:
            signature = current
            pending = "the new session boundaries are not stable yet"
            time.sleep(timeouts["poll"])
            continue
        if pids() != [new_pid]:
            raise InvalidSample("the process changed during the launch: " + str(new_pid) + " -> " + str(pids()))
        metrics, stages = candidate_metrics, candidate_stages
        break
    if metrics is None:
        raise InvalidSample(pending or "the launch never produced a stable new session")

    sample = {"session_id": session, "app_pid": new_pid, "system_total_ms": int(match.group(1)),
              "stages": stages}
    sample.update(metrics)
    if interactive:
        try:
            sample.update(verify_interaction(started_at_wall_ms, timeouts["poll"], timeouts["ui"]))
        except Unverifiable as unverifiable:
            sample.update({
                "interaction_status": "unverifiable",
                "interaction_reason": str(unverifiable),
                "restored_home": False,
            })
    return sample


def summarize(values):
    return {"median": statistics.median(values), "min": min(values), "max": max(values), "values": values}


def describe_environment():
    def prop(name):
        result = adb("shell", "getprop", name)
        return result.stdout.strip() if result.returncode == 0 else None

    version = adb("shell", "dumpsys", "package", PACKAGE).stdout
    match = re.search(r"versionName=([^\s]+)", version)
    return {
        "device": DEVICE,
        "sdk": prop("ro.build.version.sdk"),
        "release": prop("ro.build.version.release"),
        "abis": prop("ro.product.cpu.abilist"),
        "version_name": match.group(1) if match else None,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--samples", type=int, default=5)
    parser.add_argument("--warmup", type=int, default=1)
    parser.add_argument("--out", default=None)
    parser.add_argument("--interactive-check", action="store_true")
    parser.add_argument("--apk", default=None, help="fail unless the installed APK has this file's sha256")
    parser.add_argument("--stop-timeout", type=float, default=5.0)
    parser.add_argument("--start-timeout", type=float, default=10.0)
    parser.add_argument("--session-timeout", type=float, default=25.0)
    parser.add_argument("--ui-timeout", type=float, default=25.0)
    parser.add_argument("--poll", type=float, default=0.4)
    args = parser.parse_args()
    timeouts = {"stop": args.stop_timeout, "start": args.start_timeout, "session": args.session_timeout,
                "ui": args.ui_timeout, "poll": args.poll}

    environment = describe_environment()
    if args.apk:
        installed = installed_apk_hash()
        artifact = sha256(args.apk)
        if installed is None:
            print("cannot read the installed APK to compare sha256", file=sys.stderr)
            return 1
        if installed != artifact:
            print("installed APK sha256 " + installed + " does not match artifact " + artifact +
                  "; install the same build before measuring", file=sys.stderr)
            return 1
        environment["installed_apk_sha256"] = installed
        environment["artifact_sha256"] = artifact

    valid, warmups, invalid = [], [], []
    for index in range(args.warmup + args.samples):
        warmup = index < args.warmup
        try:
            # Pre-launch identity snapshot: what exists before this launch is never this launch.
            sessions = read_sessions()
            exclusion = set(sessions)
            device_bound = device_clock_bound(sessions)
            sample = launch_sample(exclusion, device_bound, args.interactive_check, timeouts)
        except InvalidSample as failure:
            invalid.append({"warmup": warmup, "reason": str(failure)})
            print("INVALID sample " + str(index + 1) + ": " + str(failure), file=sys.stderr)
            continue
        sample["discarded_warmup"] = warmup
        sample["pre_launch_sessions"] = len(exclusion)
        sample["device_clock_bound_ms"] = device_bound
        (warmups if warmup else valid).append(sample)
        print(json.dumps(sample, ensure_ascii=False))

    summary = {key: summarize([sample[key] for sample in valid]) if valid else None
               for key in REQUIRED_METRICS}
    stages = {}
    for stage in sorted({stage for sample in valid for stage in sample.get("stages", {})}):
        stages[stage] = summarize([sample["stages"][stage] for sample in valid if stage in sample["stages"]])
    interactive = None
    if args.interactive_check:
        verified = [sample for sample in valid if sample.get("interaction_status") == "verified"]
        interactive = {
            "status": "verified" if valid and len(verified) == len(valid) else
                      ("unverifiable" if valid and all(sample.get("interaction_status") == "unverifiable"
                                                       for sample in valid) else "missing"),
            "verified": bool(valid) and len(verified) == len(valid),
            "home_nav_upper_bound_ms": summarize([sample["home_nav_upper_bound_ms"] for sample in verified]) if verified else None,
            "interactive_upper_bound_ms": summarize([sample["interactive_upper_bound_ms"] for sample in verified]) if verified else None,
            "reasons": sorted({sample.get("interaction_reason") for sample in valid
                               if sample.get("interaction_status") == "unverifiable"}),
            "note": "upper bounds that include uiautomator dump/tap overhead; not product latency",
        }

    report = {
        "environment": environment,
        "requested_samples": args.samples,
        "measured_samples": len(valid),
        "warmup_samples": len(warmups),
        "invalid_samples": invalid,
        "summary": summary,
        "stages_ms": stages,
        "interactive": interactive,
        "samples": valid,
    }
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as handle:
            handle.write(text + "\n")
    print(text)

    failures = []
    if invalid:
        failures.append(str(len(invalid)) + " invalid sample(s)")
    if len(valid) < args.samples:
        failures.append("only " + str(len(valid)) + " of " + str(args.samples) + " requested samples are valid")
    missing = [key for key, value in summary.items() if value is None]
    if missing:
        failures.append("missing required metrics: " + ", ".join(missing))
    if failures:
        print("FAILED: " + "; ".join(failures), file=sys.stderr)
        return 1
    if args.interactive_check:
        status = interactive.get("status")
        if status == "unverifiable":
            print("WARNING: interactivity is unverifiable on this build: "
                  + "; ".join(interactive.get("reasons") or ["unknown reason"]), file=sys.stderr)
        elif status != "verified":
            print("FAILED: the interactivity check did not verify every sample", file=sys.stderr)
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
