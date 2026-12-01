"""Check the fairness and time boundaries of the synthetic policy comparison."""

from datetime import timedelta
import unittest

from compare_isolation_forest import (
    POLICIES, START, Session, evaluate_session, make_samples, passed_release_rule, summarize,
)
from isolation_forest import Event


class FixedDetector:
    def score_samples(self, features):
        return [-0.8 for _ in features]


class IsolationForestComparisonTest(unittest.TestCase):
    def session(self, action_rows, decision_seconds=40):
        return Session(
            "fixture", "matched_releases", "normal", "considered_changes",
            tuple(
                Event("fixture", action, outcome, START + timedelta(seconds=seconds))
                for seconds, action, outcome in action_rows
            ),
            START + timedelta(seconds=decision_seconds),
        )

    def test_scenarios_keep_splits_and_the_unseen_pattern_separate(self):
        train, calibration, evaluation = make_samples(10, 42)
        sets = [{row.session_id for row in batch} for batch in (train, calibration, evaluation)]
        self.assertEqual(len(set.union(*sets)), sum(map(len, sets)))
        self.assertTrue(all(row.label == "normal" for row in train + calibration))
        self.assertTrue(all(row.pattern != "irregular_repeat" for row in train + calibration))
        matched = [row for row in evaluation if row.scenario == "matched_releases"]
        self.assertEqual({row.label for row in matched}, {"normal", "abuse"})
        self.assertTrue(all(passed_release_rule(row) for row in matched))
        self.assertTrue(all(
            sum(event.action == "SEAT_HOLD" for event in row.events) == 2 for row in matched
        ))
        surge = [row for row in evaluation if row.scenario == "normal_surge"]
        self.assertEqual({row.events[0].timestamp for row in surge}, {START})
        self.assertTrue(all(row.label == "normal" for row in surge))

    def test_release_rule_counts_only_successes_strictly_inside_the_window(self):
        later = [(38, "SEAT_RELEASE", "RELEASED"), (39, "SEAT_RELEASE", "HOLD_EXPIRED")]
        self.assertFalse(passed_release_rule(self.session([(10, "SEAT_RELEASE", "RELEASED")] + later)))
        self.assertFalse(passed_release_rule(self.session([(40, "SEAT_RELEASE", "RELEASED")] + later)))
        self.assertTrue(passed_release_rule(self.session([(11, "SEAT_RELEASE", "RELEASED")] + later)))

    def test_decision_uses_the_previous_snapshot_without_the_candidate_hold(self):
        session = self.session([
            (36, "QUEUE_JOIN", "ADMITTED"),
            (37, "SEAT_HOLD", "HELD"),
            (37.6, "SEAT_RELEASE", "RELEASED"),
            (38.6, "SEAT_HOLD", "HELD"),
            (39.7, "SEAT_RELEASE", "RELEASED"),
            (40, "SEAT_HOLD", "HELD"),
            (41, "BOOKING_CONFIRM", "CONFIRMED"),
        ])
        row = evaluate_session(session, FixedDetector(), 0.6, 1.5)
        self.assertEqual(row["request_count_at_snapshot"], 4)
        self.assertTrue(row["release_rule"])
        self.assertTrue(row["release_and_isolation_forest"])

    def test_stale_score_keeps_ai_policy_from_restricting(self):
        session = self.session([
            (19, "SEAT_HOLD", "HELD"),
            (20, "SEAT_RELEASE", "RELEASED"),
            (21, "SEAT_HOLD", "HELD"),
            (22, "SEAT_RELEASE", "RELEASED"),
        ])
        row = evaluate_session(session, FixedDetector(), 0.6, 1.5)
        self.assertTrue(row["release_rule"])
        self.assertFalse(row["score_available"])
        self.assertFalse(row["release_and_isolation_forest"])

    def test_flag_alone_does_not_restrict_and_surge_has_no_abuse_rate(self):
        session = self.session([
            (36, "QUEUE_JOIN", "ADMITTED"),
            (37, "QUEUE_STATUS", "ADMITTED"),
            (38, "SEAT_HOLD", "SEAT_UNAVAILABLE"),
        ])
        row = evaluate_session(session, FixedDetector(), 0.6, 1.5)
        self.assertTrue(row["model_flag"])
        self.assertTrue(all(not row[policy] for policy in POLICIES))
        result = summarize("normal_surge", [row], "release_and_isolation_forest")
        self.assertEqual(result["simulated_normal_booking_rate"], 1.0)
        self.assertIsNone(result["abuse_restriction_rate"])


if __name__ == "__main__":
    unittest.main()
