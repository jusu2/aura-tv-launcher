import sys
import unittest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from measure_perf import frame_durations, summary, process_cpu, cpu_usage, android_frame_summary


class FrameStatsTest(unittest.TestCase):
    def test_parses_complete_frames_and_skips_invalid_flags(self):
        data = """stats\n---PROFILEDATA---\nFlags,IntendedVsync,FrameCompleted,\n0,1000000,11000000,\n1,1000000,31000000,\n0,2000000,22000000,\n---PROFILEDATA---\n"""
        frames = frame_durations(data)
        self.assertEqual([10.0, 20.0], frames)
        self.assertEqual({"frames": 2, "frame_budget_ms": 16.67, "p50_ms": 10.0,
                          "p95_ms": 20.0, "p99_ms": 20.0, "over_budget_percent": 50.0},
                         summary(frames, 16.67))

    def test_missing_or_malformed_frames_do_not_produce_a_false_result(self):
        self.assertEqual([], frame_durations("---PROFILEDATA---\nFlags,IntendedVsync,FrameCompleted\n0,bad,42\n---PROFILEDATA---"))
        self.assertIsNone(summary([], 20)["p95_ms"])


class AndroidFrameStatsTest(unittest.TestCase):
    def test_uses_android_jank_not_the_legacy_or_threshold_count(self):
        report = "Total frames rendered: 241\nJanky frames: 2 (0.83%)\nJanky frames (legacy): 50 (20%)\n95th percentile: 25ms"
        self.assertEqual({"frames": 241, "janky_frames": 2, "p95_ms": 25}, android_frame_summary(report))

    def test_missing_metrics_are_unknown_not_zero_jank(self):
        self.assertEqual({"frames": None, "janky_frames": None, "p95_ms": None}, android_frame_summary(''))


class ProcessCpuTest(unittest.TestCase):
    def test_process_name_may_contain_spaces_and_parentheses(self):
        fields = ["S"] + ["0"] * 19
        fields[11], fields[12], fields[19] = "150", "25", "9000"
        self.assertEqual({"pid": 42, "started": 9000, "ticks": 175},
                         process_cpu("42 (a process (name)) " + " ".join(fields)))

    def test_cpu_is_reported_against_one_core_not_the_entire_soc(self):
        before = {"pid": 42, "started": 9, "ticks": 100}
        after = {"pid": 42, "started": 9, "ticks": 130}
        measured = cpu_usage(before, after, 30, 100)
        self.assertEqual(300, measured["cpu_ms"])
        self.assertEqual(1, measured["one_core_percent"])

    def test_reused_pid_does_not_produce_a_false_improvement(self):
        with self.assertRaises(ValueError):
            cpu_usage({"pid": 42, "started": 9, "ticks": 100},
                      {"pid": 42, "started": 10, "ticks": 2}, 30, 100)

    def test_invalid_intervals_are_rejected(self):
        sample = {"pid": 42, "started": 9, "ticks": 100}
        with self.assertRaises(ValueError):
            cpu_usage(sample, sample, 0, 100)

if __name__ == "__main__":
    unittest.main()
