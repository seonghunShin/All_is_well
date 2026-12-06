"""Run repeatable booking comparisons against disposable local Spring Boot servers."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import csv
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
import json
from pathlib import Path
import re
from statistics import mean
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener


PORT_LINE = re.compile(r"Tomcat started on port (\d+)")
QUEUE = "/api/reservations/queue"
HOLDS = "/api/reservations/holds"
TRIAL_APPLICATION = "com.alliswell.booking.LocalReservationTrialApplication"


@dataclass(frozen=True)
class Shopper:
    label: str = "normal"
    party_size: int = 1
    reselections: int = 0
    preferred_row: int | None = None


SCENARIOS = {
    "normal": (Shopper(party_size=3, reselections=1), Shopper()),
    "surge": (Shopper(), Shopper(party_size=3, reselections=1), *(Shopper(),) * 4),
    "mixed": (
        Shopper(label="abuse", reselections=3),
        Shopper(preferred_row=10),
        Shopper(label="abuse", reselections=3),
        Shopper(preferred_row=12),
        Shopper(party_size=3, reselections=1),
        Shopper(),
    ),
}


class BookingError(Exception):
    def __init__(self, code):
        self.code = code
        super().__init__(code)


def http(port, path, method="GET", body=None, token=None):
    headers = {"X-Queue-Token": token} if token else {}
    if body is not None:
        headers["Content-Type"] = "application/json"
    request = Request(f"http://127.0.0.1:{port}{path}", method=method, headers=headers,
                      data=json.dumps(body).encode() if body is not None else None)
    try:
        with build_opener(ProxyHandler({})).open(request, timeout=5) as result:
            return None if result.status == 204 else json.load(result)
    except HTTPError as error:
        with error:
            try:
                code = json.load(error).get("code")
            except ValueError:
                code = None
        raise BookingError(code or f"HTTP_{error.code}") from error


@contextmanager
def managed_process(command, directory, log_name):
    with (directory / log_name).open("w", encoding="utf-8") as output:
        process = subprocess.Popen(command, cwd=directory, stdout=output, stderr=subprocess.STDOUT)
        try:
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=8)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)


@contextmanager
def server(jar, directory, mode):
    directory.mkdir()
    command = ["java", f"-Dloader.path={jar.parent / 'test-classes'}", f"-Dloader.main={TRIAL_APPLICATION}",
               "-cp", str(jar), "org.springframework.boot.loader.launch.PropertiesLauncher",
               "--booking.store=database", "--booking.admission-capacity=3",
               "--spring.datasource.url=jdbc:sqlite:trial.db", "--booking.legacy-h2-file=",
               "--ADMIN_ID=", "--ADMIN_PASSWORD=",
               f"--traffic.mode={mode}", "--traffic.scores-file=scores.json",
               "--booking.log-file=events.jsonl"]
    with managed_process(command, directory, "spring.log") as process:
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline and process.poll() is None:
            match = PORT_LINE.search((directory / "spring.log").read_text(encoding="utf-8", errors="replace"))
            if match:
                port = int(match.group(1))
                try:
                    if http(port, "/api/health").get("ok") is True:
                        break
                except (URLError, OSError, BookingError):
                    pass
            time.sleep(.15)
        else:
            raise RuntimeError(f"Spring Boot did not start. Review {directory / 'spring.log'}.")
        yield port


def now():
    return datetime.now(timezone.utc).isoformat()


@dataclass
class Result:
    sessionId: str
    label: str
    runId: str
    scenario: str
    joinedAt: str
    queueOrder: int
    partySize: int
    admittedAt: str = ""
    confirmed: bool = False
    restricted: bool = False
    seatConflicts: int = 0
    errorCode: str = ""


def seats_in_row(row, party_size, offset=0):
    return [f"{row}{column}" for column in "ABCDEF"[offset:offset + party_size]]


def complete(port, response, case, shopper):
    token = response["token"]
    try:
        deadline = time.monotonic() + 20
        while response["state"] == "WAITING" and time.monotonic() < deadline:
            time.sleep(.65)
            response = http(port, QUEUE, token=token)
        if response["state"] != "ADMITTED":
            raise BookingError("ADMISSION_TIMEOUT")
        case.admittedAt = now()
        own_row = case.queueOrder + 10
        initial = seats_in_row(shopper.preferred_row or own_row, shopper.party_size)
        if shopper.preferred_row is not None:
            time.sleep(.2)
        for _ in range(shopper.reselections):
            hold = http(port, HOLDS, "POST", {"flightKey": case.runId, "seats": initial}, token)
            time.sleep(.3)
            http(port, f"{HOLDS}/{hold['holdId']}", "DELETE", token=token)
            time.sleep(.6)
        offset = int(shopper.label == "normal" and shopper.reselections > 0)
        selected = seats_in_row(shopper.preferred_row or own_row, shopper.party_size, offset)
        try:
            hold = http(port, HOLDS, "POST", {"flightKey": case.runId, "seats": selected}, token)
        except BookingError as error:
            if error.code != "SEAT_UNAVAILABLE" or shopper.preferred_row is None:
                raise
            case.seatConflicts += 1
            selected = seats_in_row(own_row, shopper.party_size, offset)
            hold = http(port, HOLDS, "POST", {"flightKey": case.runId, "seats": selected}, token)
        time.sleep(.4)
        receipt = http(port, f"{HOLDS}/{hold['holdId']}/trial-confirm", "POST", token=token)
        case.confirmed = bool(receipt.get("reservationId"))
        if case.confirmed and set(receipt["seats"]) != set(selected):
            raise RuntimeError(f"Confirmed seat selection does not match scenario {case.runId}")
    except BookingError as error:
        case.errorCode = error.code
        case.restricted = error.code == "AI_HOLD_RESTRICTED"
    finally:
        # A failed synthetic shopper leaves through its own queue credential.
        if not case.confirmed:
            http(port, QUEUE, "DELETE", token=token)
    return case


def group(port, run_id, scenario, shoppers):
    rows = []
    pending = []
    for index, shopper in enumerate(shoppers):
        joined = now()
        try:
            response = http(port, QUEUE, "POST")
            case = Result(response["sessionId"], shopper.label, run_id, scenario, joined, index, shopper.party_size)
            pending.append((response, case, shopper))
        except BookingError as error:
            rows.append(Result("", shopper.label, run_id, scenario, joined, index,
                               shopper.party_size, errorCode=error.code))
    with ThreadPoolExecutor(max_workers=6) as workers:
        tasks = [workers.submit(complete, port, *args) for args in pending]
        rows.extend(task.result() for task in tasks)
    return rows


def events(path):
    with path.open(encoding="utf-8") as source:
        return [json.loads(line) for line in source if line.strip()]


def save_csv(path, rows):
    with path.open("w", newline="", encoding="utf-8") as output:
        writer = csv.DictWriter(output, fieldnames=list(Result.__dataclass_fields__))
        writer.writeheader()
        writer.writerows(asdict(row) for row in rows)


def write_samples(path, logs, ids):
    with path.open("w", encoding="utf-8") as output:
        for row in logs:
            if row["sessionId"] in ids:
                output.write(json.dumps(row) + "\n")


def collect_training(jar, root):
    directory = root / "data"
    with server(jar, directory, "off") as port:
        training, calibration = [], []
        for index in range(10):
            shoppers = (Shopper(), Shopper(party_size=3, reselections=1), *(Shopper(),) * (2 + index % 2))
            rows = group(port, f"sample-{index}", "normal", shoppers)
            (training if index < 5 else calibration).extend(rows)
    logs = events(directory / "events.jsonl")
    samples = []
    for name, rows in (("train", training), ("calibration", calibration)):
        path = directory / f"{name}.jsonl"
        write_samples(path, logs, {row.sessionId for row in rows if row.confirmed})
        samples.append(path)
    save_csv(directory / "sessions.csv", training + calibration)
    return samples


@contextmanager
def analysis_worker(directory, training, calibration):
    worker = Path(__file__).with_name("traffic_worker.py").resolve()
    command = [sys.executable, str(worker), "--train", str(training), "--calibrate", str(calibration),
               "--events", "events.jsonl", "--scores", "scores.json"]
    with managed_process(command, directory, "worker.log") as process:
        deadline = time.monotonic() + 45
        while not (directory / "scores.json").is_file():
            if time.monotonic() >= deadline or process.poll() is not None:
                raise RuntimeError(f"Isolation Forest worker did not start. Review {directory / 'worker.log'}.")
            time.sleep(.1)
        yield process


def exercise(port, repetitions):
    return [case for repeat in range(1, repetitions + 1)
            for name, shoppers in SCENARIOS.items()
            for case in group(port, f"{name}-{repeat}", name, shoppers)]


def preserves_fifo(rows):
    for run in {row.runId for row in rows}:
        admitted = sorted((row for row in rows if row.runId == run and row.admittedAt),
                          key=lambda row: row.queueOrder)
        times = [datetime.fromisoformat(row.admittedAt) for row in admitted]
        if times != sorted(times):
            return False
    return True


def summarize(directory, rows):
    logs = events(directory / "events.jsonl")
    enqueued = {event["sessionId"]: event["timestamp"] for event in logs if event["action"] == "QUEUE_ENQUEUED"}
    admitted = {event["sessionId"]: event["timestamp"] for event in logs if event["action"] == "QUEUE_ADMIT"}
    observed = {event["sessionId"] for event in logs
                if event["action"] == "AI_DECISION" and event["outcome"] != "SCORE_UNAVAILABLE"}
    flagged = {event["sessionId"] for event in logs
               if event["action"] == "AI_DECISION" and event["outcome"] in {"FLAGGED", "RESTRICTED", "WOULD_RESTRICT"}}
    for case in rows:
        case.joinedAt = enqueued.get(case.sessionId, case.joinedAt)
        case.admittedAt = admitted.get(case.sessionId, case.admittedAt)
    save_csv(directory / "sessions.csv", rows)
    groups = {}
    for name in SCENARIOS:
        cases = [row for row in rows if row.scenario == name]
        normal = [row for row in cases if row.label == "normal"]
        abuse = [row for row in cases if row.label == "abuse"]
        waits = [(datetime.fromisoformat(row.admittedAt) - datetime.fromisoformat(row.joinedAt)).total_seconds()
                 for row in normal if row.admittedAt]
        groups[name] = {
            "queue_fifo_ok": preserves_fifo(cases),
            "normal_sessions": len(normal),
            "normal_booking_success_rate": sum(row.confirmed for row in normal) / len(normal),
            "normal_admitted_sessions": len(waits),
            "normal_waited_sessions": sum(wait > 0 for wait in waits),
            "normal_mean_wait_seconds": round(mean(waits), 3) if waits else None,
            "normal_false_restriction_rate": sum(row.restricted for row in normal) / len(normal),
            "normal_seat_conflicts": sum(row.seatConflicts for row in normal),
            "ai_scored_sessions": sum(row.sessionId in observed for row in cases),
            "ai_flagged_normal_sessions": sum(row.sessionId in flagged for row in normal),
            "ai_flagged_abuse_sessions": sum(row.sessionId in flagged for row in abuse),
            "test_abuse_sessions": len(abuse),
            "test_abuse_restriction_rate": sum(row.restricted for row in abuse) / len(abuse) if abuse else None,
        }
    return groups


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True, help="locally built Spring Boot executable JAR")
    parser.add_argument("--output", type=Path, default=Path("logs"), help="parent folder for a new trial directory")
    parser.add_argument("--repetitions", type=int, default=3, choices=range(1, 11),
                        help="repeats of each scenario for both policies (default: 3)")
    arguments = parser.parse_args()
    jar = arguments.jar.resolve(strict=True)
    trial_class = jar.parent / "test-classes" / Path(*TRIAL_APPLICATION.split(".")).with_suffix(".class")
    if not trial_class.is_file():
        parser.error(f"Trial launcher missing at {trial_class}. Build the backend with Maven package to compile test classes.")

    arguments.output.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="comparison-", dir=arguments.output.resolve()))
    train, calibrate = collect_training(jar, root)
    rules = root / "rules"
    with server(jar, rules, "off") as port:
        rules_cases = exercise(port, arguments.repetitions)
    assisted = root / "rules-and-ai"
    with server(jar, assisted, "enforce") as port:
        with analysis_worker(assisted, train, calibrate) as worker:
            assisted_cases = exercise(port, arguments.repetitions)
            if worker.poll() is not None:
                raise RuntimeError(f"Isolation Forest worker stopped. Review {assisted / 'worker.log'}.")
    by_mode = {"rules": summarize(rules, rules_cases), "rules_and_ai": summarize(assisted, assisted_cases)}
    report = {"workload": "bounded local simulation", "repetitions": arguments.repetitions, **by_mode}
    output = root / "comparison.json"
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    summary_rows = [{"mode": mode, "scenario": scenario, **metrics}
                    for mode, groups in by_mode.items() for scenario, metrics in groups.items()]
    with (root / "comparison.csv").open("w", newline="", encoding="utf-8-sig") as csv_output:
        writer = csv.DictWriter(csv_output, fieldnames=list(summary_rows[0]))
        writer.writeheader()
        writer.writerows(summary_rows)
    print(output)


if __name__ == "__main__":
    main()
