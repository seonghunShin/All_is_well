"""Prepare disjoint normal training/calibration and labeled evaluation logs."""

import argparse
from collections import Counter
import csv
import json
from pathlib import Path
import random

from isolation_forest import observe, read_events


def read_manifest(paths):
    rows = {}
    columns = ["sessionId", "label"]
    for path in paths:
        with path.open(encoding="utf-8-sig", newline="") as source:
            reader = csv.DictReader(source)
            if not {"sessionId", "label"}.issubset(reader.fieldnames or []):
                raise ValueError(f"{path}에 sessionId,label 열이 필요합니다")
            columns.extend(name for name in reader.fieldnames if name not in columns)
            for line_number, row in enumerate(reader, 2):
                session_id = row.get("sessionId")
                if (
                    not session_id or session_id in rows
                    or row.get("label") not in {"normal", "abuse"}
                ):
                    raise ValueError(f"{path}:{line_number} 세션 중복 또는 라벨 오류")
                rows[session_id] = row
    run_ids = [bool(row.get("runId")) for row in rows.values()]
    if any(run_ids) and not all(run_ids):
        raise ValueError("runId를 사용하면 모든 세션에 runId가 필요합니다")
    return rows, columns, bool(run_ids and all(run_ids))


def split_sessions(rows, use_runs, seed, train_fraction, calibration_fraction):
    groups = {}
    for session_id, row in rows.items():
        group_id = row["runId"] if use_runs else session_id
        groups.setdefault(group_id, []).append(session_id)
    normal_groups = []
    evaluation_groups = []
    for group_id, sessions in groups.items():
        if all(rows[session]["label"] == "normal" for session in sessions):
            normal_groups.append(group_id)
        else:
            evaluation_groups.append(group_id)
    if len(normal_groups) < 2:
        raise ValueError("학습·기준 설정용으로 서로 다른 정상 실행 또는 정상 세션이 2개 이상 필요합니다")
    random.Random(seed).shuffle(normal_groups)
    train_count = max(1, min(len(normal_groups) - 1, int(len(normal_groups) * train_fraction)))
    calibration_count = max(
        1, min(len(normal_groups) - train_count, int(len(normal_groups) * calibration_fraction))
    )
    evaluation_groups.extend(normal_groups[train_count + calibration_count:])
    selected_groups = {
        "train": normal_groups[:train_count],
        "calibration": normal_groups[train_count:train_count + calibration_count],
        "evaluation": evaluation_groups,
    }
    return {
        split: {session for group in group_ids for session in groups[group]}
        for split, group_ids in selected_groups.items()
    }


def write_csv(path, rows, columns):
    with path.open("w", encoding="utf-8", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=columns)
        writer.writeheader()
        writer.writerows(rows)


def prepare(args):
    rows, columns, use_runs = read_manifest(args.manifest)
    events = [
        event for path in args.events
        for event in read_events(path, model_events_only=True)
    ]
    event_sessions = {event.session_id for event in events}
    unknown = event_sessions - rows.keys()
    if unknown:
        raise ValueError(f"매니페스트에 없는 이벤트 세션이 있습니다: {sorted(unknown)[:5]}")
    inactive = sorted(rows.keys() - event_sessions)
    splits = split_sessions(
        rows, use_runs, args.seed, args.train_fraction, args.calibration_fraction
    )
    observations = {
        row.session_id: row for row in observe(events, args.window_seconds)
    }
    for split in ("train", "calibration"):
        splits[split] = {
            session for session in splits[split]
            if session in observations and observations[session].features[0] >= args.min_samples
        }
        if len(splits[split]) < 10:
            raise ValueError(f"{split}에 요청 표본 {args.min_samples}개 이상인 정상 세션이 10개 이상 필요합니다")
    splits["evaluation"] &= event_sessions
    if not splits["evaluation"]:
        raise ValueError("평가용 실행 또는 세션이 필요합니다")
    output_paths = {
        args.output_dir / name
        for name in (
            "train.jsonl", "calibration.jsonl", "evaluation.jsonl", "labels.csv",
            "train-manifest.csv", "calibration-manifest.csv", "evaluation-manifest.csv",
            "split-summary.json",
        )
    }
    if {path.resolve() for path in output_paths} & {
        path.resolve() for path in (*args.events, *args.manifest)
    }:
        raise ValueError("출력 디렉터리가 입력 파일을 덮어쓰게 됩니다")
    if any(path.exists() for path in output_paths):
        raise ValueError("출력 파일이 이미 있습니다. 새 출력 디렉터리를 사용하세요")
    report = {
        "split_unit": "run" if use_runs else "session",
        "seed": args.seed,
        "normal_only_training_and_calibration": True,
        "manifest_sessions_without_model_events": inactive,
        "splits": {},
    }
    args.output_dir.mkdir(parents=True, exist_ok=True)
    for split, sessions in splits.items():
        selected = sorted(
            (event for event in events if event.session_id in sessions),
            key=lambda event: event.timestamp,
        )
        with (args.output_dir / f"{split}.jsonl").open("w", encoding="utf-8") as output:
            for event in selected:
                output.write(json.dumps({
                    "sessionId": event.session_id,
                    "action": event.action,
                    "outcome": event.outcome,
                    "timestamp": event.timestamp.isoformat(),
                }, ensure_ascii=False) + "\n")
        write_csv(
            args.output_dir / f"{split}-manifest.csv",
            [rows[session] for session in sorted(sessions)], columns,
        )
        report["splits"][split] = {
            "sessions": len(sessions),
            "events": len(selected),
            "labels": dict(Counter(rows[session]["label"] for session in sessions)),
            "runIds": sorted({rows[session]["runId"] for session in sessions}) if use_runs else [],
        }
    write_csv(
        args.output_dir / "labels.csv",
        [
            {"sessionId": session, "label": rows[session]["label"]}
            for session in sorted(splits["evaluation"])
        ],
        ["sessionId", "label"],
    )
    report["normal_sessions_below_minimum_samples"] = sorted(
        session for session, row in observations.items()
        if rows[session]["label"] == "normal" and row.features[0] < args.min_samples
        and session not in splits["evaluation"]
    )
    (args.output_dir / "split-summary.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--events", type=Path, action="append", required=True)
    parser.add_argument("--manifest", type=Path, action="append", required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--train-fraction", type=float, default=0.5)
    parser.add_argument("--calibration-fraction", type=float, default=0.25)
    parser.add_argument("--window-seconds", type=int, default=120)
    parser.add_argument("--min-samples", type=int, default=3)
    args = parser.parse_args()
    if not 0 < args.train_fraction < 1 or not 0 < args.calibration_fraction < 1:
        parser.error("학습·기준 설정 비율은 각각 0 초과 1 미만이어야 합니다")
    if args.train_fraction + args.calibration_fraction >= 1:
        parser.error("학습·기준 설정 비율의 합은 1 미만이어야 합니다")
    if args.window_seconds <= 0 or args.min_samples <= 0:
        parser.error("관찰 시간과 최소 요청 표본 수는 양수여야 합니다")
    try:
        report = prepare(args)
    except (OSError, ValueError) as error:
        parser.error(str(error))
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
