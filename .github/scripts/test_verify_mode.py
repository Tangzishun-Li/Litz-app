"""Exercise the lightweight trigger without Gradle or a hosted runner."""
import unittest

from verify_mode import select


def source(version, code):
    return (f'versionName = if (migrationFile == null) "{version}" else "4.1"\n'
            f'versionCode = if (migrationFile == null) {code} else 18\n')


class VerifyMode(unittest.TestCase):
    def test_pr_cannot_request_a_build(self):
        self.assertEqual(select("pull_request", "full"), "quick")

    def test_dependencies_do_not_trigger_packaging(self):
        old = source("5.4.1", 56)
        self.assertEqual(select("push", before=old, after=old + "\n// dependencies"), "quick")

    def test_registration_builds_once_on_main(self):
        self.assertEqual(select("push", before=source("5.4.0", 55),
                                after=source("5.4.1", 56)), "candidate")

    def test_invalid_history_does_not_produce_a_package(self):
        with self.assertRaises(ValueError):
            select("push", before=source("5.4.0", 55), after=source("5.4.1", 55))

    def test_explicit_modes(self):
        for mode in ("quick", "candidate", "full"):
            self.assertEqual(select("workflow_dispatch", mode), mode)
        with self.assertRaises(ValueError):
            select("workflow_dispatch", "unknown")


if __name__ == "__main__":
    unittest.main()
