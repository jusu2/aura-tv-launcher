import unittest

from tools.verify_baseline_profile import method_matches, parse_javap_methods, parse_rule


class VerifyBaselineProfileTest(unittest.TestCase):
    def test_parses_class_and_method_rules(self):
        self.assertIsNone(parse_rule("   # comment"))
        self.assertIsNone(parse_rule(""))
        self.assertEqual(
            parse_rule("Lcom/gathin/tvhome/MainActivity;"),
            ("class", "com/gathin/tvhome/MainActivity", None, None),
        )
        self.assertEqual(
            parse_rule("HSPLcom/gathin/tvhome/motion/TileMotion;->apply*(F)V"),
            ("method", "com/gathin/tvhome/motion/TileMotion", "apply*", "(F)V"),
        )

    def test_parses_javap_output_and_matches_wildcards(self):
        sample = """
Compiled from "FocusHighlight.kt"
public final class com.gathin.tvhome.motion.TileMotion {
  public final void apply$app_sideload(float);
    descriptor: (F)V

  public final void moveTo(float, boolean);
    descriptor: (FZ)V
}
"""
        methods = parse_javap_methods(sample)
        self.assertIn(("apply$app_sideload", "(F)V"), methods)
        self.assertIn(("moveTo", "(FZ)V"), methods)
        self.assertTrue(method_matches("apply*", "(F)V", methods))
        self.assertTrue(method_matches("moveTo", "(FZ)V", methods))
        self.assertFalse(method_matches("apply", "(F)V", methods))


if __name__ == "__main__":
    unittest.main()
