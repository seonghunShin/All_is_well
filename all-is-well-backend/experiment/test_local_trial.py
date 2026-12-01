"""Verify comparison metrics on small fixtures without launching a server."""

import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from run_local_trial import BookingError, Result, Shopper, complete, preserves_fifo, summarize


START = "2026-11-30T00:00:00Z"
FIRST = "2026-11-30T00:00:01Z"
SECOND = "2026-11-30T00:00:02Z"


class ComparisonMetricsTest(unittest.TestCase):
    def test_mixed_shopper_switches_to_own_available_seat_after_conflict(self):
        shopper = Shopper(preferred_row=10)
        row = Result("shopper", "normal", "mixed-1", "mixed", START, 1, 1)
        responses = [BookingError("SEAT_UNAVAILABLE"), {"holdId": "hold"},
                     {"reservationId": "booking", "seats": ["11A"]}]
        with patch("run_local_trial.http", side_effect=responses) as request, patch("run_local_trial.time.sleep"):
            completed = complete(4000, {"token": "test-token", "state": "ADMITTED"}, row, shopper)
        self.assertTrue(completed.confirmed)
        self.assertFalse(completed.restricted)
        self.assertEqual(completed.seatConflicts, 1)
        self.assertEqual(request.call_args_list[0].args[3]["seats"], ["10A"])
        self.assertEqual(request.call_args_list[1].args[3]["seats"], ["11A"])

    def test_detects_out_of_order_admission_and_allows_simultaneous_admissions(self):
        first = Result("first", "normal", "surge-1", "surge", START, 0, 1, admittedAt=SECOND)
        second = Result("second", "normal", "surge-1", "surge", START, 1, 1, admittedAt=FIRST)
        self.assertFalse(preserves_fifo([first, second]))
        second.admittedAt = SECOND
        self.assertTrue(preserves_fifo([second, first]))

    def test_counts_failed_starts_in_success_rate_and_separates_flags_from_restrictions(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            rows = [
                Result("family", "normal", "normal-1", "normal", START, 0, 3, confirmed=True),
                Result("surge", "normal", "surge-1", "surge", START, 0, 1, confirmed=True),
                Result("shopper", "normal", "mixed-1", "mixed", START, 1, 1, confirmed=True, seatConflicts=1),
                Result("", "normal", "mixed-1", "mixed", START, 2, 1, errorCode="QUEUE_FULL"),
                Result("repeat", "abuse", "mixed-1", "mixed", START, 0, 1),
            ]
            events = [
                {"sessionId": "shopper", "action": "QUEUE_ENQUEUED", "outcome": "WAITING", "timestamp": START},
                {"sessionId": "shopper", "action": "QUEUE_ADMIT", "outcome": "ADMITTED", "timestamp": SECOND},
                {"sessionId": "repeat", "action": "AI_DECISION", "outcome": "FLAGGED", "timestamp": FIRST},
            ]
            (directory / "events.jsonl").write_text("\n".join(map(json.dumps, events)) + "\n", encoding="utf-8")

            mixed = summarize(directory, rows)["mixed"]

        self.assertEqual(mixed["normal_booking_success_rate"], .5)
        self.assertEqual(mixed["normal_mean_wait_seconds"], 2)
        self.assertEqual(mixed["normal_seat_conflicts"], 1)
        self.assertEqual(mixed["ai_scored_sessions"], 1)
        self.assertEqual(mixed["ai_flagged_abuse_sessions"], 1)
        self.assertEqual(mixed["test_abuse_restriction_rate"], 0)
        self.assertEqual(mixed["normal_false_restriction_rate"], 0)


if __name__ == "__main__":
    unittest.main()
