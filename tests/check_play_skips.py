"""The list of tests the Play edition skips names real tests, and the count after a run catches any other skip."""
from pathlib import Path
import re
import tempfile
import unittest

import count_tests

TESTS = Path(__file__).parent


class PlaySkips(unittest.TestCase):
    def test_every_listed_test_exists_once(self):
        names = count_tests.listed()
        self.assertEqual(len(names), len(set(names)))
        self.assertGreater(len(names), 0)
        bodies = {}
        for file in TESTS.glob('*.kt'):
            text = file.read_text(encoding='utf-8')
            starts = list(re.finditer(r'^(?:\w+ )*class (\w+)', text, re.M))
            for start, following in zip(starts, starts[1:] + [None]):
                bodies[start.group(1)] = text[start.start():following.start() if following else None]
        missing = [name for name in names if not re.search(rf'@Test\b[^\n]*(?:\n[^\n]*)?\bfun {name.split(".")[1]}\(', bodies.get(name.split('.')[0], ''))]
        self.assertEqual([], missing, 'renamed or removed tests must leave PlayEditionSkips.kt too')

    def run_of(self, edition, outcomes, expected=('ATest.one',)):
        with tempfile.TemporaryDirectory() as folder:
            cases = ''.join(f'<testcase classname="app.{name.split(".")[0]}" name="{name.split(".")[1]}">{child}</testcase>' for name, child in outcomes.items())
            Path(folder, 'TEST-a.xml').write_text(f'<testsuite>{cases}</testsuite>', encoding='utf-8')
            return count_tests.check(folder, edition, expected)

    def test_only_the_listed_tests_may_be_skipped_and_only_in_the_play_edition(self):
        skipped = {'ATest.one': '<skipped/>', 'ATest.two': ''}
        summary, error = self.run_of('play', skipped)
        self.assertIsNone(error)
        self.assertIn('2 tests, 1 passed, 0 failed, 1 skipped', summary)
        self.assertIsNotNone(self.run_of('full', skipped)[1])
        self.assertIsNone(self.run_of('full', {'ATest.one': '', 'ATest.two': ''})[1])
        self.assertIsNotNone(self.run_of('play', {'ATest.one': '', 'ATest.two': ''})[1], 'a listed test that ran must leave the list')
        self.assertIsNotNone(self.run_of('play', {'ATest.one': '<skipped/>', 'ATest.two': '<skipped/>'})[1])
        self.assertIsNotNone(self.run_of('play', {})[1])


if __name__ == '__main__':
    unittest.main()
