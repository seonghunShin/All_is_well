"""Compare seat-hold policies on synthetic booking logs with a virtual clock."""

import argparse
from collections import deque
import csv
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
import json
import math
from pathlib import Path
from random import Random
import tempfile

from isolation_forest import Event, FEATURE_NAMES, classification, fit_detector, observe
from traffic_worker import score_snapshot


START = datetime(2026, 1, 1, tzinfo=timezone.utc)
WORKER_INTERVAL = timedelta(seconds=0.5)
RELEASE_WINDOW = timedelta(seconds=30)
SCORE_OPTIONS = argparse.Namespace(
    window_seconds=120, stale_seconds=15, min_samples=3, max_sessions=2000
)
TARGET_FPR = 0.05
MEDIAN_INTERVAL = FEATURE_NAMES.index("median_request_interval_seconds")
POLICIES = ("release_rule", "release_and_interval", "release_and_isolation_forest")
SCENARIOS = ("matched_releases", "normal_surge", "unseen_patterns")

# Steps give the delay after the previous event, followed by the action and outcome.
HELD = ("SEAT_HOLD", "HELD")
RELEASED = ("SEAT_RELEASE", "RELEASED")
UNAVAILABLE = ("SEAT_HOLD", "SEAT_UNAVAILABLE")
EXISTS = ("SEAT_HOLD", "HOLD_EXISTS")
PATTERNS = {
    "direct": (),
    "considered_changes": ((3, HELD), (5, RELEASED), (3, HELD), (5, RELEASED)),
    "quick_changes": ((2, HELD), (0.9, RELEASED), (1.4, HELD), (0.8, RELEASED)),
    "normal_retries": (
        (2, HELD), (0.9, RELEASED), (1.5, UNAVAILABLE),
        (0.9, HELD), (0.45, EXISTS), (2.5, RELEASED),
    ),
    "rapid_repeat": ((0.6, HELD), (0.35, RELEASED), (0.35, HELD), (0.35, RELEASED)),
    "irregular_repeat": (
        (0.6, UNAVAILABLE), (2.9, HELD), (0.45, EXISTS),
        (0.55, RELEASED), (3, HELD), (1.35, RELEASED),
    ),
}
NORMAL_PATTERNS = ("direct", "considered_changes", "quick_changes", "normal_retries")
FAST_NORMAL_PATTERNS = ("quick_changes", "normal_retries")


@dataclass(frozen=True)
class Session:
    session_id: str
    scenario: str
    label: str
    pattern: str
    events: tuple[Event, ...]
    decision_at: datetime

    @property
    def snapshot_at(self):
        # A snapshot generated in the same instant as the decision is not guaranteed.
        elapsed = self.decision_at - START - timedelta(microseconds=1)
        return START + (elapsed // WORKER_INTERVAL) * WORKER_INTERVAL


def make_session(split, scenario, index, label, pattern, rng):
    session_id = f"{split}-{scenario}-{label}-{pattern}-{index}"
    arrival = START if scenario == "normal_surge" else START + timedelta(seconds=index)
    wait_seconds = rng.randint(8, 26) if scenario == "normal_surge" else rng.randint(2, 7)
    events = [Event(session_id, "QUEUE_JOIN", "WAITING", arrival)]
    for second in range(1, wait_seconds, 2):
        events.append(Event(
            session_id, "QUEUE_STATUS", "WAITING", arrival + timedelta(seconds=second)
        ))
    time = arrival + timedelta(seconds=wait_seconds)
    events.append(Event(session_id, "QUEUE_STATUS", "ADMITTED", time))
    for delay, (action, outcome) in PATTERNS[pattern]:
        time += timedelta(seconds=delay * rng.uniform(0.75, 1.25))
        events.append(Event(session_id, action, outcome, time))
    decision_at = time + timedelta(seconds=rng.uniform(0.2, 1.6))
    return Session(session_id, scenario, label, pattern, tuple(events), decision_at)


def make_samples(n, seed):
    samples = []
    for offset, split in enumerate(("train", "calibrate", "evaluate")):
        rng = Random(seed + offset)
        groups = [("reference", "normal", pattern) for pattern in NORMAL_PATTERNS]
        if split == "evaluate":
            groups = [
                ("matched_releases", "normal", "considered_changes"),
                ("matched_releases", "abuse", "rapid_repeat"),
                ("normal_surge", "normal", "direct"),
                ("normal_surge", "normal", "quick_changes"),
                ("normal_surge", "normal", "normal_retries"),
                ("unseen_patterns", "normal", "normal_retries"),
                ("unseen_patterns", "abuse", "irregular_repeat"),
            ]
        samples.append([
            make_session(split, scenario, index, label, pattern, rng)
            for scenario, label, pattern in groups
            for index in range(n)
        ])
    return samples


def passed_release_rule(session):
    recent_releases = [
        event for event in session.events
        if session.decision_at - RELEASE_WINDOW < event.timestamp < session.decision_at
        and (event.action, event.outcome) == RELEASED
    ]
    return len(recent_releases) >= 2


def snapshot_observation(session):
    since = session.snapshot_at - timedelta(seconds=SCORE_OPTIONS.window_seconds)
    visible = [event for event in session.events if since <= event.timestamp <= session.snapshot_at]
    fresh_since = session.decision_at - timedelta(seconds=SCORE_OPTIONS.stale_seconds)
    if not any(
        event.action != "HOLD_EXPIRED" and event.timestamp >= fresh_since for event in visible
    ):
        return None
    rows = observe(visible, SCORE_OPTIONS.window_seconds)
    return rows[0] if rows and rows[0].features[0] >= SCORE_OPTIONS.min_samples else None


def evaluate_session(session, model, score_threshold, interval_threshold):
    gate = passed_release_rule(session)
    snapshot = score_snapshot(
        deque(session.events), model, score_threshold, session.snapshot_at, SCORE_OPTIONS
    )
    score = snapshot["scores"].get(session.session_id)
    if score and session.decision_at - datetime.fromisoformat(score["observedAt"]) > timedelta(
        seconds=SCORE_OPTIONS.stale_seconds
    ):
        score = None
    observation = snapshot_observation(session)
    interval = observation.features[MEDIAN_INTERVAL] if observation is not None else None
    timing_flag = interval is not None and interval < interval_threshold
    ai_flag = bool(score and score["flagged"])
    return {
        "session_id": session.session_id,
        "scenario": session.scenario,
        "label": session.label,
        "pattern": session.pattern,
        "decision_at": session.decision_at.isoformat(),
        "snapshot_at": session.snapshot_at.isoformat(),
        "request_count_at_snapshot": observation.features[0] if observation is not None else None,
        "median_request_interval_seconds": interval,
        "score_available": score is not None,
        "anomaly_score": score["score"] if score else None,
        "model_flag": ai_flag,
        "release_rule": gate,
        "release_and_interval": gate and timing_flag,
        "release_and_isolation_forest": gate and ai_flag,
    }


def ratio(numerator, denominator):
    return numerator / denominator if denominator else None


def summarize(scenario, rows, policy):
    counts = classification(rows, policy)
    abuse = counts["true_positive"] + counts["false_negative"]
    normal = counts["false_positive"] + counts["true_negative"]
    fast_normal = [
        row for row in rows if row["label"] == "normal" and row["pattern"] in FAST_NORMAL_PATTERNS
    ]
    fast_normal_allowed = sum(not row[policy] for row in fast_normal)
    gate_rows = [row for row in rows if row["release_rule"]]
    return {
        "scenario": scenario,
        "policy": policy,
        "abuse_sessions": abuse,
        "abuse_restricted": counts["true_positive"],
        "abuse_restriction_rate": counts["detection_rate"],
        "normal_sessions": normal,
        "normal_wrongly_restricted": counts["false_positive"],
        "normal_wrong_restriction_rate": counts["false_positive_rate"],
        "simulated_normal_booking_rate": ratio(counts["true_negative"], normal),
        "fast_normal_sessions": len(fast_normal),
        "simulated_fast_normal_booking_rate": ratio(fast_normal_allowed, len(fast_normal)),
        "decision_score_coverage": ratio(sum(row["score_available"] for row in rows), len(rows)),
        "gate_score_coverage": ratio(sum(row["score_available"] for row in gate_rows), len(gate_rows)),
    }


def compare(n, seed):
    training, calibration, evaluation = make_samples(n, seed)
    train_rows = [
        row for session in training if (row := snapshot_observation(session)) is not None
    ]
    # Calibrate both optional checks on the same normal sessions where the gate applies.
    calibration_rows = [
        row for session in calibration
        if passed_release_rule(session) and (row := snapshot_observation(session)) is not None
    ]
    model, score_threshold, _ = fit_detector(train_rows, calibration_rows, TARGET_FPR, seed)
    intervals = sorted(row.features[MEDIAN_INTERVAL] for row in calibration_rows)
    interval_threshold = intervals[math.floor(TARGET_FPR * len(intervals))]
    rows = [
        evaluate_session(session, model, score_threshold, interval_threshold)
        for session in evaluation
    ]
    report = {
        "environment": "synthetic_log_replay",
        "seed": seed,
        "sessions_per_group": n,
        "training_sessions_with_observations": len(train_rows),
        "calibration_sessions_with_release_rule_and_observations": len(calibration_rows),
        "target_calibration_false_positive_rate": TARGET_FPR,
        "model_threshold": score_threshold,
        "median_interval_threshold_seconds": interval_threshold,
        "snapshot_interval_seconds": WORKER_INTERVAL.total_seconds(),
        "results": [
            summarize(scenario, [row for row in rows if row["scenario"] == scenario], policy)
            for scenario in SCENARIOS
            for policy in POLICIES
        ],
    }
    return report, rows


def write_csv(path, rows):
    with path.open("w", encoding="utf-8-sig", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sessions-per-group", type=int, default=40)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()
    if args.sessions_per_group < 10:
        parser.error("--sessions-per-group must be at least 10")
    if not 0 <= args.seed <= 2**32 - 1:
        parser.error("--seed must be between 0 and 4294967295")
    report, rows = compare(args.sessions_per_group, args.seed)
    logs = Path(__file__).resolve().parents[1] / "logs"
    logs.mkdir(exist_ok=True)
    directory = Path(tempfile.mkdtemp(prefix="isolation-forest-comparison-", dir=logs))
    write_csv(directory / "comparison.csv", report["results"])
    write_csv(directory / "sessions.csv", rows)
    (directory / "comparison.json").write_text(
        json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8"
    )
    print(f"Result files: {directory}")


if __name__ == "__main__":
    main()
