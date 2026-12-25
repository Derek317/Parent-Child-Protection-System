"""Exercise release publication with local Git and a refusing/fake GitHub CLI."""
from pathlib import Path
import hashlib
import json
import os
import shutil
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'scripts/publish-release.sh'


class ReleasePublication(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.log = self.root / 'gh.jsonl'
        (self.bin / 'gh').write_text('''#!/usr/bin/env python3
from pathlib import Path
import json, os, sys
args=sys.argv[1:]
row={'args':args}
if '--notes-file' in args:
    row['notes']=Path(args[args.index('--notes-file')+1]).read_text()
if args[:2]==['release','upload']:
    row['assets']={Path(p).name:Path(p).read_bytes().hex() for p in args if Path(p).is_file()}
with open(os.environ['FAKE_GH_LOG'],'a') as f:f.write(json.dumps(row)+'\\n')
if args[:2]==['release','view']:sys.exit(0 if os.environ.get('FAKE_RELEASE_EXISTS')=='1' else 1)
if args[:2]==['release','upload'] and os.environ.get('FAKE_UPLOAD_FAIL')=='1':sys.exit(1)
''')
        (self.bin / 'gh').chmod(0o700)
        self.git('init', '-q', '-b', 'main')
        self.git('-c', 'user.name=Release test', '-c', 'user.email=test@example.invalid',
                 'commit', '--allow-empty', '-qm', 'fixture')
        self.sha = self.git('rev-parse', 'HEAD').strip()
        self.git('tag', '4.7')
        (self.root / 'docs/releases').mkdir(parents=True)
        (self.root / 'docs/releases/4.7.md').write_text('# 4.7\nTwo-way conversation archive.\n')

    def git(self, *args):
        return subprocess.check_output(['git', *args], cwd=self.root, text=True)

    def publish(self, files=('app-release.apk', 'app-release.aab'), **overrides):
        shutil.rmtree(self.root / 'release-artifacts', ignore_errors=True)
        (self.root / 'release-artifacts').mkdir()
        for name in files: (self.root / 'release-artifacts' / name).write_bytes(b'' if name.startswith('empty') else b'test-only artifact ' + name.encode())
        if self.log.exists(): self.log.unlink()
        env = os.environ.copy()
        env.update(PATH=str(self.bin)+os.pathsep+env['PATH'], RUNNER_TEMP=str(self.root),
                   GITHUB_REPOSITORY='example/family', GITHUB_SHA=self.sha,
                   GITHUB_REF_NAME='4.7', GITHUB_SERVER_URL='https://github.com', GITHUB_RUN_ID='123',
                   APK_SHA256=self.digest('app-release.apk'), BUNDLE_SHA256=self.digest('app-release.aab'), APK_VERIFIED='true', MODEL_PACKAGED='true', FAKE_GH_LOG=str(self.log))
        env.update(overrides)
        result = subprocess.run(['bash', str(SCRIPT)], cwd=self.root, env=env, text=True, capture_output=True)
        rows = [json.loads(x) for x in self.log.read_text().splitlines()] if self.log.exists() else []
        return result, rows

    @staticmethod
    def digest(name):
        return hashlib.sha256(b'test-only artifact ' + name.encode()).hexdigest()

    @staticmethod
    def calls(rows, action):
        return [r for r in rows if r['args'][:2] == ['release', action]]

    def test_a_version_tag_publishes_the_apk_and_the_play_bundle_with_one_checksum_file(self):
        result, rows = self.publish()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['view', 'create', 'upload', 'edit'], [r['args'][1] for r in rows])
        create, upload, edit = rows[1:]
        self.assertIn('--verify-tag', create['args'])
        files = {'Convoy-4.7.apk', 'Convoy-4.7-play-unsigned.aab'}
        self.assertEqual(files | {'SHA256SUMS'}, set(upload['assets']))
        self.assertEqual(b'test-only artifact app-release.aab', bytes.fromhex(upload['assets']['Convoy-4.7-play-unsigned.aab']))
        checksums = {name.lstrip('*'): digest for digest, name in (line.split() for line in bytes.fromhex(upload['assets']['SHA256SUMS']).decode().splitlines())}
        self.assertEqual({name: hashlib.sha256(bytes.fromhex(upload['assets'][name])).hexdigest() for name in files}, checksums)
        self.assertIn('Two-way conversation archive.', edit['notes'])
        self.assertIn('includes the analysis model (about 1.1 GB)', edit['notes'])
        self.assertIn('repository does not contain the model file', edit['notes'])
        self.assertIn('must be signed with the upload key before it goes to Google Play', edit['notes'])
        self.assertIn('/actions/runs/123', edit['notes'])

    def test_a_new_release_is_a_draft_until_every_file_is_in_it(self):
        _, rows = self.publish()
        self.assertIn('--draft', rows[1]['args'])
        self.assertIn('--draft=false', rows[-1]['args'])
        self.assertIn('--latest', rows[-1]['args'])
        result, rows = self.publish(FAKE_UPLOAD_FAIL='1')
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(['view', 'create', 'upload'], [r['args'][1] for r in rows], 'a draft without files must stay unpublished')

    def test_nothing_is_published_unless_both_files_and_the_model_are_there(self):
        self.git('tag', '4.9-beta.1')
        (self.root / 'docs/releases/4.9-beta.1.md').write_text('# Local beta notes\n')
        cases = [dict(files=()), dict(files=('app-release.apk',)), dict(files=('app-release.aab',)),
                 dict(files=('a.apk', 'b.apk', 'app-release.aab')), dict(files=('a.apk', 'a.aab', 'b.aab')),
                 dict(files=('empty.apk', 'a.aab')), dict(files=('a.apk', 'empty.aab')),
                 dict(MODEL_PACKAGED=''), dict(MODEL_PACKAGED='false'), dict(APK_VERIFIED='false')]
        for tag in ('4.7', '4.9-beta.1'):
            for case in cases:
                with self.subTest(tag=tag, case=case):
                    result, rows = self.publish(GITHUB_REF_NAME=tag, **case)
                    self.assertNotEqual(0, result.returncode)
                    self.assertIn('::error::', result.stdout)
                    self.assertEqual([], rows)

    def test_only_the_files_the_build_jobs_reported_are_published(self):
        for name in ('APK_SHA256', 'BUNDLE_SHA256'):
            for value in ('', self.digest('another file'), self.digest('app-release.apk')[:63]):
                with self.subTest(name=name, value=value):
                    result, rows = self.publish(**{name: value})
                    self.assertNotEqual(0, result.returncode)
                    self.assertIn('is not the file its build job reported', result.stdout)
                    self.assertEqual([], rows)

    def test_beta_release_is_prerelease_and_never_latest(self):
        self.git('tag','4.9-beta.1')
        (self.root / 'docs/releases/4.9-beta.1.md').write_text('# Local beta notes\n')
        result,rows=self.publish(GITHUB_REF_NAME='4.9-beta.1')
        self.assertEqual(0,result.returncode,result.stderr)
        self.assertIn('--prerelease',rows[-1]['args'])
        self.assertIn('--latest=false',rows[-1]['args'])
        self.assertIn('Convoy-4.9-beta.1-play-unsigned.aab',self.calls(rows,'upload')[0]['assets'])

    def test_existing_release_is_updated_without_creating_another(self):
        result, rows = self.publish(FAKE_RELEASE_EXISTS='1')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['view', 'upload', 'edit'], [r['args'][1] for r in rows])

    def test_an_incomplete_upload_to_an_existing_release_fails_and_says_so_in_its_notes(self):
        result, rows = self.publish(FAKE_UPLOAD_FAIL='1', FAKE_RELEASE_EXISTS='1')
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('edit', rows[-1]['args'][1])
        self.assertIn('incomplete', rows[-1]['notes'].lower())
        self.assertNotIn('--draft=false', rows[-1]['args'])

    def test_mismatched_tag_stops_before_any_github_mutation(self):
        result, rows = self.publish(GITHUB_SHA='0'*40)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], rows)

    def test_missing_release_notes_stop_before_any_github_mutation(self):
        (self.root / 'docs/releases/4.7.md').unlink()
        result, rows = self.publish()
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], rows)

    def prepare_hotfix(self):
        self.git('-c','user.name=Release test','-c','user.email=test@example.invalid','commit','--allow-empty','-qm','hotfix')
        self.sha=self.git('rev-parse','HEAD').strip()
        self.git('tag','4.7-hotfix.1')

    def test_hotfix_updates_existing_release_without_moving_original_tag(self):
        original=self.git('rev-parse','refs/tags/4.7').strip();self.prepare_hotfix()
        result,rows=self.publish(GITHUB_REF_NAME='4.7-hotfix.1',FAKE_RELEASE_EXISTS='1')
        self.assertEqual(0,result.returncode,result.stderr)
        edit=next(row for row in rows if row['args'][:2]==['release','edit'])
        self.assertEqual('4.7',edit['args'][2]);self.assertIn(self.sha,edit['notes'])
        upload=next(row for row in rows if row['args'][:2]==['release','upload'])
        self.assertEqual({'Convoy-4.7.apk','Convoy-4.7-play-unsigned.aab','SHA256SUMS'},set(upload['assets']))
        self.assertEqual(original,self.git('rev-parse','refs/tags/4.7').strip())

    def test_hotfix_never_changes_which_release_is_latest(self):
        # A hotfix of an older release must not be promoted over a newer final release.
        self.prepare_hotfix()
        result,rows=self.publish(GITHUB_REF_NAME='4.7-hotfix.1',FAKE_RELEASE_EXISTS='1')
        self.assertEqual(0,result.returncode,result.stderr)
        edit=next(row for row in rows if row['args'][:2]==['release','edit'])
        self.assertFalse([a for a in edit['args'] if a.startswith('--latest')],edit['args'])
        # Replacing the hotfix APK of the same release is deliberate and documented (hotfix.2 -> hotfix.3).
        upload=next(row for row in rows if row['args'][:2]==['release','upload'])
        self.assertIn('--clobber',upload['args'])

    def test_failed_hotfix_never_changes_existing_notes_or_apk(self):
        self.prepare_hotfix()
        for case in (dict(APK_VERIFIED=''),dict(files=('app-release.aab',)),dict(files=('app-release.apk',))):
            with self.subTest(case=case):
                result,rows=self.publish(GITHUB_REF_NAME='4.7-hotfix.1',FAKE_RELEASE_EXISTS='1',**case)
                self.assertNotEqual(0,result.returncode)
                self.assertEqual([],rows)

    def test_hotfix_never_creates_an_unrelated_missing_release(self):
        self.prepare_hotfix()
        result,rows=self.publish(GITHUB_REF_NAME='4.7-hotfix.1')
        self.assertNotEqual(0,result.returncode)
        self.assertFalse(any(row['args'][:2] in (['release','create'],['release','upload']) for row in rows))


if __name__ == '__main__': unittest.main()
