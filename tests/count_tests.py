"""Count the Android tests of one run and check which were skipped. Usage: count_tests.py <test-results folder> [full|play]

The full edition may skip none. The Play edition must skip exactly the tests listed in PlayEditionSkips.kt.
"""
import os
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET


def listed(source=Path(__file__).with_name('PlayEditionSkips.kt')):
    names, owner = [], ''
    for block in re.findall(r'"""(.*?)"""', source.read_text(encoding='utf-8'), re.S):
        for word in block.split():
            if word.endswith(':'): owner = word[:-1]
            else: names.append(f'{owner}.{word}')
    return names


def check(results, edition, expected):
    """Returns (summary, error or None)."""
    cases = [case for file in sorted(Path(results).glob('*.xml')) for case in ET.parse(file).getroot().iter('testcase')]
    skipped = {f"{case.get('classname').split('.')[-1]}.{case.get('name')}" for case in cases if case.find('skipped') is not None}
    failed = sum(case.find('failure') is not None or case.find('error') is not None for case in cases)
    summary = f'{edition} edition: {len(cases)} tests, {len(cases) - len(skipped) - failed} passed, {failed} failed, {len(skipped)} skipped' + \
        (' because they need Instagram capture (PlayEditionSkips.kt)' if edition == 'play' else '')
    if not cases: return summary, 'No test results were found.'
    wanted = set(expected) if edition == 'play' else set()
    wrong = sorted(skipped ^ wanted)
    return summary, 'The skipped tests are not the expected ones: ' + ', '.join(wrong) if wrong else None


if __name__ == '__main__':
    summary, error = check(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else os.environ.get('IG_GUARD_EDITION', 'full'), listed())
    print(summary)
    if error: sys.exit(f'::error::{error}')
