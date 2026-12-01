"""Regression checks for local log collection and live score snapshots."""

import argparse
from collections import deque
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import tempfile
import unittest

from isolation_forest import Event
from prepare_dataset import prepare, split_sessions
from traffic_worker import EventTail, score_snapshot, write_snapshot


class FixedDetector:
    def score_samples(self, features):
        return [-0.8 for _ in features]


class TrafficToolsTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.now = datetime(2026, 11, 30, 12, tzinfo=timezone.utc)
        self.args = argparse.Namespace(
            window_seconds=120, stale_seconds=15, min_samples=3, max_sessions=2
        )

    def tearDown(self):
        self.directory.cleanup()

    def record(self, session, action="QUEUE_STATUS", offset=0):
        return {
            "sessionId": session,
            "action": action,
            "outcome": "WAITING",
            "timestamp": (self.now + timedelta(seconds=offset)).isoformat(),
        }

    def test_tail_waits_for_complete_line_and_ignores_feedback(self):
        path = self.root / "events.jsonl"
        record = json.dumps(self.record("session"))
        path.write_text(record[:20], encoding="utf-8")
        tail = EventTail(path)
        self.assertEqual(tail.read_available(), [])
        with path.open("a", encoding="utf-8") as output:
            output.write(record[20:] + "\n")
            output.write(json.dumps(self.record("session", "AI_DECISION")) + "\n")
            output.write('{"action":"CLIENT_METRIC"}\n')
            output.write('bad json\n')
        events = tail.read_available()
        self.assertEqual([event.session_id for event in events], ["session"])
        self.assertEqual(tail.invalid_lines, 1)
        self.assertEqual(tail.read_available(), [])

    def test_tail_handles_truncation_and_replacement(self):
        path = self.root / "events.jsonl"
        path.write_text(json.dumps(self.record("first-long-session")) + "\n", encoding="utf-8")
        tail = EventTail(path)
        self.assertEqual(tail.read_available()[0].session_id, "first-long-session")
        path.write_text(json.dumps(self.record("next")) + "\n", encoding="utf-8")
        self.assertEqual(tail.read_available()[0].session_id, "next")
        replacement = self.root / "replacement.jsonl"
        replacement.write_text(json.dumps(self.record("replacement")) + "\n", encoding="utf-8")
        replacement.replace(path)
        self.assertEqual(tail.read_available()[0].session_id, "replacement")

    def test_snapshot_requires_samples_removes_stale_and_preserves_observation_time(self):
        events = deque(maxlen=20)
        for session, offsets in {
            "fresh": [-5, -4, -3], "small": [-1, 0],
            "idle": [-30, -29, -28], "expired": [-150, -149, -148],
        }.items():
            events.extend(
                Event(session, "QUEUE_STATUS", "WAITING", self.now + timedelta(seconds=offset))
                for offset in offsets
            )
        events.append(Event("idle", "HOLD_EXPIRED", "EXPIRED", self.now))
        snapshot = score_snapshot(events, FixedDetector(), 0.6, self.now, self.args)
        self.assertEqual(set(snapshot["scores"]), {"fresh"})
        score = snapshot["scores"]["fresh"]
        self.assertTrue(score["flagged"])
        self.assertEqual(score["score"], 0.8)
        self.assertEqual(score["observedAt"], "2026-11-30T11:59:57Z")
        self.assertFalse(any(event.session_id == "expired" for event in events))
        path = self.root / "scores.json"
        write_snapshot(path, snapshot)
        self.assertEqual(json.loads(path.read_text(encoding="utf-8")), snapshot)
        self.assertEqual(list(self.root.glob("*.tmp")), [])

    def test_run_split_holds_out_entire_mixed_run(self):
        rows = {
            "normal-1": {"runId": "normal-a", "label": "normal"},
            "normal-2": {"runId": "normal-b", "label": "normal"},
            "mixed-normal": {"runId": "mixed", "label": "normal"},
            "mixed-abuse": {"runId": "mixed", "label": "abuse"},
        }
        splits = split_sessions(rows, True, 42, 0.5, 0.25)
        self.assertEqual(splits["evaluation"], {"mixed-normal", "mixed-abuse"})
        self.assertFalse(splits["train"] & splits["calibration"])

    def test_dataset_preserves_manifest_and_published_label_format(self):
        events_path = self.root / "events.jsonl"
        manifest_path = self.root / "manifest.csv"
        lines = []
        manifest = ["sessionId,label,runId,scenario"]
        for run, count in (("normal-a", 12), ("normal-b", 12), ("mixed", 4)):
            for index in range(count):
                session = f"{run}-{index}"
                label = "abuse" if run == "mixed" and index % 2 else "normal"
                manifest.append(f"{session},{label},{run},fixture")
                lines.extend(json.dumps(self.record(session, offset=offset)) for offset in (-2, -1, 0))
        events_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        with events_path.open("a", encoding="utf-8") as output:
            output.write('{"action":"AI_DECISION"}\n')
            output.write('{"action":"CLIENT_METRIC"}\n')
        manifest_path.write_text("\n".join(manifest) + "\n", encoding="utf-8")
        args = argparse.Namespace(
            events=[events_path], manifest=[manifest_path], output_dir=self.root / "dataset",
            seed=42, train_fraction=0.5, calibration_fraction=0.25,
            window_seconds=120, min_samples=3,
        )
        report = prepare(args)
        self.assertEqual(report["split_unit"], "run")
        self.assertEqual(report["splits"]["evaluation"]["sessions"], 4)
        self.assertEqual((args.output_dir / "labels.csv").read_text().splitlines()[0], "sessionId,label")
        self.assertIn("scenario", (args.output_dir / "train-manifest.csv").read_text().splitlines()[0])
        with self.assertRaisesRegex(ValueError, "이미 있습니다"):
            prepare(args)


if __name__ == "__main__":
    unittest.main()
