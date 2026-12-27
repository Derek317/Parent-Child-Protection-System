"""Static checks that keep production secrets, deployment and signing on protected refs only."""
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

import yaml

REPO = Path(__file__).resolve().parents[1]
TEXT = (REPO / '.github/workflows/build-apk.yml').read_text(encoding='utf-8')
WORKFLOW = yaml.safe_load(TEXT)
JOBS = WORKFLOW['jobs']
# Actions that could not be resolved to a commit SHA must be listed here (and in the report). None today.
UNPINNED_ALLOWED = set()
PROTECTED = "needs.plan.outputs.protected == 'true'"
DEPLOY = "github.ref == 'refs/heads/main'"
VERSION = WORKFLOW['env']['VER_NAME']
GRADLE_JOBS = ('app-test', 'app-test-play', 'build', 'play-bundle')


def steps(job):
    return JOBS[job].get('steps', [])


class SigningOnlyOnProtectedRefs(unittest.TestCase):
    def test_every_step_using_apk_secrets_is_gated_on_protected_refs(self):
        found = 0
        for name, job in JOBS.items():
            self.assertNotIn('APK_', yaml.safe_dump({k: v for k, v in job.items() if k != 'steps'}), f'job {name} exposes signing secrets job-wide')
            for step in job.get('steps', []):
                if 'secrets.APK_' in yaml.safe_dump(step):
                    found += 1
                    self.assertIn(PROTECTED, step.get('if', ''), f"step {step.get('name')!r} uses signing secrets without the protected-ref condition")
                    self.assertEqual('sign', name)
        self.assertGreaterEqual(found, 1)
        self.assertEqual('release', JOBS['sign']['environment'])
        self.assertIn(PROTECTED, JOBS['sign']['if'])

    def test_no_gradle_plugin_or_cache_runs_beside_the_signing_key(self):
        for name in GRADLE_JOBS:
            self.assertNotIn('secrets.', yaml.safe_dump(JOBS[name]), name)
            self.assertNotIn('environment', JOBS[name], name)
        for step in steps('sign'):
            text = yaml.safe_dump(step)
            self.assertNotRegex(text, r'(?i)gradlew?\b|cache', step.get('name'))
        # The key signs only what the build job of this run compiled.
        self.assertEqual(['ig-guard-unsigned-apk'], [s['with']['name'] for s in steps('sign') if s.get('uses', '').startswith('actions/download-artifact@')])
        self.assertIn("needs.build.result == 'success'", JOBS['sign']['if'])

    def test_steps_on_other_refs_never_receive_secrets(self):
        for name, job in JOBS.items():
            for step in job.get('steps', []):
                dumped = yaml.safe_dump(step)
                if 'secrets.' in dumped and 'secrets.APK_' not in dumped:
                    self.assertEqual('relay-prod', job.get('environment'), f"{step.get('name')!r} uses a secret outside relay-prod")
                    self.assertIn(DEPLOY, job.get('if', ''))

    def plan_script(self):
        step = next(s for s in steps('plan') if s.get('id') == 'ref')
        return step['run']

    def classify(self, ref, version=VERSION, notes=None):
        with tempfile.TemporaryDirectory() as folder:
            Path(folder, 'docs/releases').mkdir(parents=True)
            for name in [ref.rsplit('/', 1)[1].split('-hotfix')[0]] if notes is None else notes:
                Path(folder, 'docs/releases', name + '.md').write_text('# Notes')
            output = Path(folder, 'output')
            output.touch()
            subprocess.run(['bash', '-c', self.plan_script()], env={'GITHUB_REF': ref, 'VER_NAME': version, 'GITHUB_OUTPUT': output.as_posix(), 'PATH': '/usr/bin:/bin'},
                           cwd=folder, capture_output=True, text=True, check=True)
            return dict(line.split('=', 1) for line in output.read_text().splitlines())

    def test_plan_accepts_only_main_and_release_tags(self):
        for ref, version in (('refs/heads/main', '4.9'), ('refs/tags/4.9', '4.9'), ('refs/tags/4.9.1', '4.9.1'), ('refs/tags/4.9-beta.3', '4.9'), ('refs/tags/4.8-hotfix.4', '4.8')):
            self.assertEqual({'protected': 'true'}, self.classify(ref, version), ref)
        for ref in ('refs/heads/experiment', 'refs/heads/main-2', 'refs/heads/release/4.9', 'refs/tags/foo', 'refs/tags/4.9-rc.1',
                    'refs/tags/4.8-hotfix.0', 'refs/tags/v4.9', 'refs/tags/4.9.1.1', 'refs/pull/1/merge', 'refs/tags/4.9-beta.1x',
                    'refs/tags/model-beacon'):
            self.assertEqual({'protected': 'false'}, self.classify(ref), ref)

    def test_a_version_tag_must_name_the_version_the_app_carries(self):
        for suffix in ('', '-beta.1', '-hotfix.12'):
            self.assertEqual({'protected': 'true'}, self.classify(f'refs/tags/{VERSION}{suffix}'))
        for tag in ('6.1', '6.1-hotfix.4', '6.2', f'{VERSION}0-beta.1', '7.0'):
            with self.assertRaises(subprocess.CalledProcessError) as stopped:
                self.classify(f'refs/tags/{tag}')
            self.assertIn(f"The tag is {tag} but the app's version is {VERSION}", stopped.exception.stdout)
        # A tag without its release notes stops here too, before anything is built.
        for tag, notes in ((VERSION, []), (f'{VERSION}-hotfix.1', [f'{VERSION}-hotfix.1']), (f'{VERSION}-beta.1', [VERSION])):
            with self.assertRaises(subprocess.CalledProcessError) as stopped:
                self.classify(f'refs/tags/{tag}', notes=notes)
            self.assertIn('Release notes are missing', stopped.exception.stdout)
        self.assertEqual({'protected': 'true'}, self.classify('refs/heads/main', notes=[]))
        self.assertTrue(steps('plan')[0]['uses'].startswith('actions/checkout@'))
        # The plan job is the first one and every signing, bundling and publishing job needs it.
        self.assertNotIn('needs', JOBS['plan'])
        for job in ('build', 'sign', 'play-bundle', 'release', 'relay-deploy'):
            self.assertIn('plan', JOBS[job]['needs'], job)

    def test_the_version_is_written_once(self):
        self.assertEqual('6.2.1', VERSION)
        self.assertEqual(1, len(re.findall(r'VER_NAME[=:]', TEXT)))
        self.assertIn('versionName "$VER_NAME"', TEXT)
        self.assertIn("""grep -qF "versionName='$VER_NAME'" """.strip(), TEXT)

    def test_unsigned_artifact_and_short_retention_on_other_refs(self):
        uploads = [s for s in steps('build') if s.get('uses', '').startswith('actions/upload-artifact@')]
        self.assertEqual(['ig-guard-unsigned-apk'], [s['with']['name'] for s in uploads])
        self.assertEqual(7, uploads[0]['with']['retention-days'])

    def test_model_beacon_tag_never_signs_or_releases(self):
        # The model's storage release must stay inert: no sign job, so no secrets, no packaging, no publish.
        self.assertEqual({'protected': 'false'}, self.classify('refs/tags/model-beacon'))
        self.assertIn(PROTECTED, JOBS['release']['if'])


class ReleaseCarriesTheModel(unittest.TestCase):
    def step(self, job, name):
        return next(s for s in steps(job) if s.get('name') == name)

    def test_model_is_packaged_only_on_verified_version_tag_builds(self):
        package = self.step('sign', 'Package release APK with the model')
        for needle in (PROTECTED, "startsWith(github.ref, 'refs/tags/')", "steps.verify.outputs.signed_verified == 'true'"):
            self.assertIn(needle, package['if'])
        names = [s.get('name') for s in steps('sign')]
        self.assertLess(names.index('Sign the APK'), names.index('Verify signed APK'))
        self.assertLess(names.index('Verify signed APK'), names.index('Package release APK with the model'))
        # Ordinary main and branch builds never fetch the model: the only download is in this tag-only step.
        self.assertEqual(1, TEXT.count('$MODEL_URL"'))
        for name, job in JOBS.items():
            for other in job.get('steps', []):
                if other is not package:
                    if other.get('name') != 'Install Gradle, checked against its pinned SHA-256':
                        self.assertNotIn('curl', other.get('run', ''), other.get('name'))
                    self.assertNotIn('MODEL_URL', other.get('run', ''), other.get('name'))
                    self.assertNotIn('package_with_model', other.get('run', ''), other.get('name'))

    def test_model_url_is_defined_once_and_matches_the_pinned_file_name(self):
        url = JOBS['sign']['env']['MODEL_URL']
        self.assertEqual('https://github.com/Derek317/Parent-Child-Protection-System/releases/download/model-beacon/', url.rsplit('/', 1)[0] + '/')
        name = re.search(r'const\s+val\s+FILE_NAME\s*=\s*"([^"]+)"', (REPO / 'RiskModel.kt').read_text(encoding='utf-8')).group(1)
        self.assertEqual(name, url.rsplit('/', 1)[1])
        self.assertEqual(1, TEXT.count('releases/download/model-beacon'))

    def test_passwords_reach_the_packager_only_through_its_environment(self):
        package = self.step('sign', 'Package release APK with the model')
        self.assertEqual({'APK_KEYSTORE_BASE64': '${{ secrets.APK_KEYSTORE_BASE64 }}',
                          'IG_GUARD_KEYSTORE_PASSWORD': '${{ secrets.APK_KEYSTORE_PASSWORD }}',
                          'APK_KEY_ALIAS': '${{ secrets.APK_KEY_ALIAS }}',
                          'IG_GUARD_KEY_PASSWORD': '${{ secrets.APK_KEY_PASSWORD }}'}, package['env'])
        run = package['run']
        for forbidden in ('--ks-pass', '--key-pass', 'PASSWORD"', 'set -x', 'echo "$APK', 'echo "$IG_GUARD'):
            self.assertNotIn(forbidden, run)
        self.assertIn('mktemp "$RUNNER_TEMP/ig-guard-key.', run)
        self.assertIn('trap \'rm -f "$keystore"', run)
        self.assertIn('--build-tools "$ANDROID_HOME/build-tools/36.0.0"', run)
        self.assertIn('< /dev/null', run)
        self.assertNotIn('secrets.', yaml.safe_dump(JOBS['release']))

    def test_release_publishes_only_the_apk_with_the_model_and_the_play_bundle(self):
        upload = self.step('sign', 'Upload release APK with the model')
        self.assertEqual('ig-guard-release-apk', upload['with']['name'])
        self.assertEqual(3, upload['with']['retention-days'])
        self.assertEqual('error', upload['with']['if-no-files-found'])
        downloads = [s for s in steps('release') if s.get('uses', '').startswith('actions/download-artifact@')]
        self.assertEqual({'ig-guard-release-apk': 'release-artifacts', 'convoy-play-bundle-unsigned': 'release-artifacts'}, {s['with']['name']: s['with']['path'] for s in downloads})
        publish = self.step('release', 'Publish the release')
        self.assertEqual('${{ needs.sign.outputs.model_packaged }}', publish['env']['MODEL_PACKAGED'])
        self.assertEqual('${{ needs.sign.outputs.signed_verified }}', publish['env']['APK_VERIFIED'])

    def test_the_release_job_gets_the_checksums_from_the_jobs_that_made_the_files(self):
        publish = self.step('release', 'Publish the release')
        self.assertEqual('${{ needs.sign.outputs.apk_sha256 }}', publish['env']['APK_SHA256'])
        self.assertEqual('${{ needs.play-bundle.outputs.bundle_sha256 }}', publish['env']['BUNDLE_SHA256'])
        self.assertEqual('${{ steps.package_model.outputs.apk_sha256 }}', JOBS['sign']['outputs']['apk_sha256'])
        self.assertEqual('${{ steps.bundle.outputs.bundle_sha256 }}', JOBS['play-bundle']['outputs']['bundle_sha256'])
        self.assertIn('sha256sum "$out"', self.step('sign', 'Package release APK with the model')['run'])

    def test_a_rerun_can_replace_every_artifact(self):
        uploads = [s for job in JOBS for s in steps(job) if s.get('uses', '').startswith('actions/upload-artifact@')]
        self.assertEqual(4, len(uploads))
        for upload in uploads:
            self.assertIs(True, upload['with'].get('overwrite'), upload['with']['name'])


class DeploymentIsolation(unittest.TestCase):
    def test_cloudflare_secrets_only_in_the_deploy_job_bound_to_relay_prod(self):
        for name, job in JOBS.items():
            has = 'secrets.CLOUDFLARE' in yaml.safe_dump(job)
            self.assertEqual(name == 'relay-deploy', has, name)
        deploy = JOBS['relay-deploy']
        self.assertEqual('relay-prod', deploy['environment'])
        self.assertEqual(DEPLOY, deploy['if'].replace('${{ ', '').replace(' }}', '').strip())
        # No tag deploys, not even a hotfix tag: relay code goes live only after it was merged to main.
        self.assertNotIn('refs/tags', deploy['if'])

    def test_live_smoke_runs_only_where_deploy_runs(self):
        for name, job in JOBS.items():
            if 'npm run smoke' in yaml.safe_dump(job):
                self.assertEqual('relay-deploy', name)
        self.assertNotIn('smoke', yaml.safe_dump(JOBS['relay-test']))

    def test_concurrency_keeps_refs_apart_and_serialises_deploys(self):
        self.assertIn('github.ref', WORKFLOW['concurrency']['group'])
        self.assertEqual('ig-guard-relay-deploy', JOBS['relay-deploy']['concurrency']['group'])
        self.assertFalse(JOBS['relay-deploy']['concurrency']['cancel-in-progress'])

    def test_the_setup_guide_says_relay_code_goes_live_only_from_main(self):
        doc = (REPO / 'docs/cloudflare-relay-setup.md').read_text(encoding='utf-8')
        self.assertIn('A tag never deploys the relay', doc)

    def test_a_release_needs_the_signed_apk_with_the_model_and_the_play_bundle(self):
        condition = JOBS['release']['if']
        self.assertNotIn('always()', condition)
        self.assertNotIn('skipped', condition)
        for needle in (PROTECTED, 'refs/tags/', "needs.sign.result == 'success'", "needs.sign.outputs.signed_verified == 'true'",
                       "needs.sign.outputs.model_packaged == 'true'", "needs.play-bundle.result == 'success'"):
            self.assertIn(needle, condition)
        self.assertEqual({'plan', 'sign', 'play-bundle'}, set(JOBS['release']['needs']))
        # The relay tests, both app test runs and the build stand between a commit and its release.
        self.assertIn("needs.relay-test.result == 'success'", JOBS['build']['if'])
        self.assertIn("needs.relay-deploy.result == 'success' || needs.relay-deploy.result == 'skipped'", JOBS['build']['if'])

    def test_deploy_and_signing_wait_for_the_app_tests_which_hold_no_secrets(self):
        for name in ('app-test', 'app-test-play'):
            tests = JOBS[name]
            self.assertNotIn('needs', tests)
            self.assertIn('Run regression checks', [s.get('name') for s in tests['steps']])
            self.assertIn('Count the tests that ran and were skipped', [s.get('name') for s in tests['steps']])
            for job in ('relay-deploy', 'build'):
                self.assertIn(name, JOBS[job]['needs'], job)
            self.assertIn(f"needs.{name}.result == 'success'", JOBS['build']['if'])
        self.assertEqual({'IG_GUARD_EDITION': 'play'}, JOBS['app-test-play']['env'])
        self.assertEqual(JOBS['app-test']['steps'], JOBS['app-test-play']['steps'])
        # The build and signing jobs do not run the tests themselves: they only start after they passed.
        for job in ('build', 'sign'):
            self.assertNotIn('Run regression checks', [s.get('name') for s in steps(job)])
        self.assertNotIn('always()', str(JOBS['relay-deploy'].get('if')))
        self.assertNotIn('!cancelled()', str(JOBS['relay-deploy'].get('if')))  # default: every needed job must succeed


class GradleIsPinned(unittest.TestCase):
    INSTALL = 'Install Gradle, checked against its pinned SHA-256'

    def test_gradle_is_checked_against_a_pinned_checksum_before_it_runs(self):
        for name in GRADLE_JOBS:
            names = [s.get('name') for s in steps(name)]
            run = steps(name)[names.index(self.INSTALL)]['run']
            self.assertRegex(run, r'\b[0-9a-f]{64}\b')
            self.assertLess(run.index('curl '), run.index('sha256sum --check --strict'))
            self.assertLess(run.index('sha256sum --check --strict'), run.index('unzip '))
            first = next(i for i, s in enumerate(steps(name)) if re.search(r'^\s*(until )?gradle ', s.get('run', ''), re.M))
            self.assertLess(names.index(self.INSTALL), first, name)
        self.assertNotIn('gradle-version', TEXT)

    def test_every_gradle_call_checks_the_dependencies(self):
        calls = [l.strip() for l in TEXT.splitlines() if re.match(r'\s*(until )?gradle \w', l)]
        self.assertEqual(3, len(calls))
        for call in calls:
            self.assertIn('--dependency-verification strict', call)

    def test_only_the_test_jobs_use_a_shared_gradle_cache(self):
        for name, job in JOBS.items():
            has = 'gradle/actions/setup-gradle@' in yaml.safe_dump(job)
            self.assertEqual(name in ('app-test', 'app-test-play'), has, name)


class ThirdPartyActionsArePinned(unittest.TestCase):
    def test_every_uses_is_a_full_commit_sha_with_a_tag_comment(self):
        for number, line in enumerate(TEXT.splitlines(), 1):
            match = re.search(r'\buses:\s*(\S+)(.*)$', line)
            if not match:
                continue
            action, rest = match.groups()
            if action.startswith('./') or action in UNPINNED_ALLOWED:
                continue
            self.assertRegex(action, r'^[\w.-]+/[\w./-]+@[0-9a-f]{40}$', f'line {number}: {action} is not pinned to a commit SHA')
            self.assertRegex(rest, r'#\s*v\d', f'line {number}: missing tag comment')


class ReleaseVersionAndHotfixSafety(unittest.TestCase):
    @staticmethod
    def run_with(marker):
        return next(st['run'] for job in JOBS.values() for st in job.get('steps', []) if marker in st.get('run', ''))

    def version_code(self, version, run):
        lines = [l.strip() for l in self.run_with('VER_CODE=').splitlines() if l.strip().startswith(('IFS=. read', 'if [ ${{ github.run_number }}', 'VER_CODE='))]
        script = chr(10).join(lines).replace('${{ github.run_number }}', str(run))
        out = subprocess.run(['bash', '-c', script + chr(10) + 'echo "$VER_CODE"'], env={'PATH': '/usr/bin:/bin', 'VER_NAME': version}, capture_output=True, text=True, check=True)
        return int(out.stdout.strip())

    def test_an_older_release_hotfix_never_outranks_a_newer_release(self):
        self.assertLess(self.version_code('6.1', 9999), self.version_code(VERSION, 1))
        self.assertLess(self.version_code('5.2.9', 999), self.version_code('6.0', 1))
        self.assertLess(self.version_code('6.0.3', 277), self.version_code('6.0.3', 278))
        self.assertLess(self.version_code('6.0.3', 999), self.version_code('6.0.3', 1000))
        self.assertLess(self.version_code('20.99.99', 9999), 2_100_000_000)

    def test_the_build_stops_instead_of_wrapping_at_run_10000(self):
        with self.assertRaises(subprocess.CalledProcessError):
            self.version_code('6.0.3', 10000)
        self.assertGreater(self.version_code('6.0.3', 1), 100 + 999)

    def test_an_older_commit_does_not_replace_the_relay_of_the_current_main(self):
        steps_ = JOBS['relay-deploy']['steps']
        self.assertEqual(0, steps_[0].get('with', {}).get('fetch-depth'))
        deploy = next(st['run'] for st in steps_ if 'npm run deploy' in st.get('run', ''))
        guard = 'if ! git merge-base --is-ancestor origin/main HEAD; then'
        self.assertIn(guard, deploy)
        self.assertLess(deploy.index(guard), deploy.index('npm run deploy'))

    def signing_check(self, ref):
        script = self.run_with('configured=0').split('umask 077')[0]
        env = {'PATH': '/usr/bin:/bin', 'GITHUB_REF': ref, 'GITHUB_STEP_SUMMARY': '/dev/null', 'APK_KEYSTORE_BASE64': '', 'APK_KEYSTORE_PASSWORD': '', 'APK_KEY_ALIAS': '', 'APK_KEY_PASSWORD': ''}
        return subprocess.run(['bash', '-c', script], env=env, capture_output=True, text=True).returncode

    def test_a_tag_without_signing_secrets_fails_instead_of_publishing_no_apk(self):
        self.assertNotEqual(0, self.signing_check('refs/tags/6.0.3'))
        self.assertEqual(0, self.signing_check('refs/heads/main'))


class ModelAssetPack(unittest.TestCase):
    def test_the_model_ships_as_an_install_time_asset_pack_only_when_a_model_is_given(self):
        assemble = TEXT.split('run: &assemble_android |', 1)[1].split('      - name:', 1)[0]
        block = assemble.split('if [ -n "${IG_GUARD_MODEL_PACK:-}" ]; then', 1)[1].split('          fi', 1)[0]
        self.assertIn("id 'com.android.asset-pack'", block)
        self.assertIn('packName = "model_pack"', block)
        self.assertIn('deliveryType = "install-time"', block)
        self.assertIn('model_pack/src/main/assets/risk/', block)
        self.assertIn("include(\":model_pack\")", block)
        self.assertIn("assetPacks = [':model_pack']", block)
        self.assertIn("id 'com.android.asset-pack' version '8.13.2' apply false", assemble)


class PlayBundle(unittest.TestCase):
    def test_the_play_bundle_job_holds_no_secrets_and_runs_only_on_protected_tags(self):
        job = JOBS['play-bundle']
        text = TEXT.split('\n  play-bundle:\n', 1)[1].split('\n  release:\n', 1)[0]
        self.assertNotIn('secrets.', text)
        self.assertNotIn('environment', job)
        self.assertIn(PROTECTED, job['if'])
        self.assertIn("startsWith(github.ref, 'refs/tags/')", job['if'])
        self.assertEqual('play', job['env']['IG_GUARD_EDITION'])
        self.assertIn("!cancelled() && needs.sign.result == 'success'", job['if'])
        self.assertEqual(7, next(st for st in job['steps'] if 'upload-artifact' in st.get('uses', ''))['with']['retention-days'])

    def test_an_empty_relay_url_fails_the_bundle_task_as_it_fails_the_apk_task(self):
        self.assertIn("tasks.matching { it.name in ['packageRelease', 'bundleRelease'] }.configureEach {", TEXT)
        self.assertIn('[RELAY_CONFIG] Deploy and configure the relay before release packaging.', TEXT)

    def test_the_play_edition_has_its_own_package_name_and_the_full_edition_keeps_its_own(self):
        self.assertIn('full) CAPTURE_SERVICES=true; APP_ID=app.family.igguard; ', TEXT)
        self.assertIn('play) CAPTURE_SERVICES=false; APP_ID=app.family.convoy; ', TEXT)
        self.assertIn('applicationId "$APP_ID"', TEXT)
        self.assertNotIn('app.family.igguard.INTERNAL', TEXT)
        self.assertEqual(2, TEXT.count('android:name="${applicationId}.INTERNAL"'))
        build = next(st for st in JOBS['play-bundle']['steps'] if st.get('name') == 'Build the unsigned Play bundle')['run']
        self.assertIn('app.family.convoy', build)
        self.assertIn('sha256sum "$bundle"', build)
        self.assertRegex(build, r'`\$sha256\\`"\n\s*\} >> "\$GITHUB_STEP_SUMMARY"')
        # The bundle's list and manifest are searched as files: nothing pipes unzip into a grep that can stop early.
        self.assertNotRegex(build, r'unzip[^\n]*\|\s*grep')


class ManifestSurface(unittest.TestCase):
    def test_no_browsable_link_reaches_the_app(self):
        self.assertNotIn('android.intent.category.BROWSABLE', TEXT)
        self.assertNotIn('android:scheme="igguard" android:host="pair"', TEXT)

    def test_an_export_file_can_be_shared_into_the_app(self):
        activity = TEXT.split('android:name=".MainActivity"', 1)[1].split('</activity>', 1)[0]
        send = activity.split('<action android:name="android.intent.action.SEND" />', 1)[1].split('</intent-filter>', 1)[0]
        self.assertIn('<category android:name="android.intent.category.DEFAULT" />', send)
        for mime in ('application/zip', 'application/json', 'text/html'):
            self.assertIn(f'<data android:mimeType="{mime}" />', send)
        self.assertEqual(3, send.count('android:mimeType'))

    def test_resource_strings_have_no_unescaped_apostrophe(self):
        for value in re.findall(r'<string name="[^"]+">(.*?)</string>', TEXT):
            self.assertIsNone(re.search(r"(?<!\\)'", value), value)


if __name__ == '__main__':
    unittest.main()
