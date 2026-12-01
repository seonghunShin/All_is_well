"""Train once on normal logs, then publish rolling local traffic scores."""

import argparse
from collections import deque
from datetime import datetime, timedelta, timezone
import json
import math
import os
from pathlib import Path
import sys
import tempfile
import time

from isolation_forest import ACTIONS, fit_detector, observe, parse_event, read_events


class EventTail:
    """Read complete JSONL records, including records appended after startup."""

    def __init__(self, path):
        self.path = path
        self.position = 0
        self.identity = None
        self.discarding = False
        self.invalid_lines = 0

    def read_available(self):
        events = []
        try:
            source = self.path.open("rb")
        except FileNotFoundError:
            return events
        with source:
            stat = os.fstat(source.fileno())
            identity = (stat.st_dev, stat.st_ino)
            if identity != self.identity or stat.st_size < self.position:
                self.position = 0
                self.discarding = False
                self.identity = identity
            source.seek(self.position)
            for _ in range(10000):
                line = source.readline(65537)
                if not line:
                    break
                complete = line.endswith(b"\n")
                if not complete and len(line) <= 65536 and not self.discarding:
                    break
                self.position = source.tell()
                if self.discarding:
                    self.discarding = not complete
                    continue
                if len(line) > 65536:
                    self.invalid_lines += 1
                    self.discarding = not complete
                    continue
                if not line.strip():
                    continue
                try:
                    data = json.loads(line.decode("utf-8-sig"))
                    if not isinstance(data, dict):
                        raise ValueError("JSON 객체가 필요합니다")
                    if data.get("action") not in ACTIONS:
                        continue
                    events.append(parse_event(data))
                except (UnicodeError, KeyError, TypeError, ValueError):
                    self.invalid_lines += 1
        return events


def utc_iso(timestamp):
    return timestamp.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")


def score_snapshot(events, model, threshold, now, args):
    cutoff = now - timedelta(seconds=args.window_seconds)
    recent = [event for event in events if cutoff <= event.timestamp <= now]
    events.clear()
    events.extend(recent)
    latest = {}
    for event in recent:
        if event.action != "HOLD_EXPIRED":
            latest[event.session_id] = max(
                latest.get(event.session_id, event.timestamp), event.timestamp
            )
    fresh_cutoff = now - timedelta(seconds=args.stale_seconds)
    eligible = {
        session_id
        for session_id, timestamp in sorted(
            latest.items(), key=lambda item: item[1], reverse=True
        )[: args.max_sessions]
        if timestamp >= fresh_cutoff
    }
    observations = [
        row
        for row in observe(
            [event for event in recent if event.session_id in eligible],
            args.window_seconds,
        )
        if row.features[0] >= args.min_samples
    ]
    scores = {}
    if observations:
        values = model.score_samples([row.features for row in observations])
        for row, value in zip(observations, values):
            score = -float(value)
            if math.isfinite(score):
                scores[row.session_id] = {
                    "score": score,
                    "flagged": bool(score > threshold),
                    "observedAt": utc_iso(latest[row.session_id]),
                }
    return {"generatedAt": utc_iso(now), "scores": scores}


def write_snapshot(path, snapshot):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=path.parent,
            prefix=f".{path.name}.", suffix=".tmp", delete=False,
        ) as output:
            temporary = Path(output.name)
            json.dump(snapshot, output, ensure_ascii=False, allow_nan=False)
            output.write("\n")
            output.flush()
            os.fsync(output.fileno())
        for attempt in range(3):
            try:
                os.replace(temporary, path)
                break
            except PermissionError:
                # A reader on Windows may briefly hold the previous snapshot open.
                if attempt == 2:
                    raise
                time.sleep(0.04)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--train", type=Path, required=True)
    parser.add_argument("--calibrate", type=Path, required=True)
    parser.add_argument("--events", type=Path, required=True)
    parser.add_argument("--scores", type=Path, required=True)
    parser.add_argument("--window-seconds", type=int, default=120)
    parser.add_argument("--interval-seconds", type=float, default=0.5)
    parser.add_argument("--stale-seconds", type=float, default=15)
    parser.add_argument("--min-samples", type=int, default=3)
    parser.add_argument("--max-events", type=int, default=50000)
    parser.add_argument("--max-sessions", type=int, default=2000)
    parser.add_argument("--target-fpr", type=float, default=0.05)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--now", help="--once용 시간대가 있는 ISO 시각")
    args = parser.parse_args()
    positive = (
        args.window_seconds, args.interval_seconds, args.stale_seconds,
        args.min_samples, args.max_events, args.max_sessions,
    )
    if any(not math.isfinite(value) or value <= 0 for value in positive):
        parser.error("시간, 최소 표본 수, 저장 상한은 유한한 양수여야 합니다")
    if not 0 <= args.target_fpr < 1:
        parser.error("목표 오탐률은 0 이상 1 미만이어야 합니다")
    if args.now and not args.once:
        parser.error("--now는 --once와 함께 사용하세요")
    paths = [path.resolve() for path in (args.train, args.calibrate, args.events, args.scores)]
    if len(set(paths)) != len(paths):
        parser.error("학습, 기준 설정, 실시간 이벤트, 점수 파일은 서로 달라야 합니다")
    try:
        fixed_now = datetime.fromisoformat(args.now) if args.now else None
        if fixed_now is not None and fixed_now.utcoffset() is None:
            raise ValueError("--now에 시간대가 필요합니다")
        training, calibration = [
            [
                row for row in observe(
                    read_events(path, model_events_only=True), args.window_seconds
                )
                if row.features[0] >= args.min_samples
            ]
            for path in (args.train, args.calibrate)
        ]
        model, threshold, _ = fit_detector(
            training, calibration, args.target_fpr, args.seed
        )
        print(json.dumps({
            "training_sessions": len(training),
            "calibration_sessions": len(calibration),
            "score_threshold": threshold,
            "snapshot": str(args.scores),
        }), flush=True)
        events = deque(maxlen=args.max_events)
        tail = EventTail(args.events)
        invalid_reported = 0
        ready = False
        while True:
            started = time.monotonic()
            position = tail.position
            events.extend(tail.read_available())
            if args.once:
                while tail.position != position:
                    position = tail.position
                    events.extend(tail.read_available())
            now = fixed_now or datetime.now(timezone.utc)
            write_snapshot(args.scores, score_snapshot(events, model, threshold, now, args))
            if not ready:
                print(json.dumps({"status": "ready", "snapshot": str(args.scores)}), flush=True)
                ready = True
            if tail.invalid_lines != invalid_reported:
                print(f"무시한 잘못된 이벤트 행 수: {tail.invalid_lines}", file=sys.stderr)
                invalid_reported = tail.invalid_lines
            if args.once:
                break
            time.sleep(max(0, args.interval_seconds - (time.monotonic() - started)))
    except ModuleNotFoundError:
        parser.error("experiment/requirements.txt의 scikit-learn 설치가 필요합니다")
    except (OSError, ValueError) as error:
        parser.error(str(error))
    except KeyboardInterrupt:
        return


if __name__ == "__main__":
    main()
