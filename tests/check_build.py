"""Exercise real keystore checks; only apksigner is replaced locally."""
from pathlib import Path
import base64
import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[1]
SECRETS = ('APK_KEYSTORE_BASE64', 'APK_KEYSTORE_PASSWORD', 'APK_KEY_ALIAS', 'APK_KEY_PASSWORD')

class SigningMaterialExposure(unittest.TestCase):
    def test_workflow_contains_secret_references_not_embedded_signing_material(self):
        text = (REPO / '.github/workflows/build-apk.yml').read_text()
        # Report location only: never echo the matched secret in a failed CI assertion.
        for number, line in enumerate(text.splitlines(), 1):
            if re.search(r'[A-Za-z0-9+/]{1024,}={0,2}', line):
                self.fail(f'Embedded signing/container material in workflow line {number}')
            if re.search(r'''\b(?:storePassword|keyPassword)\s+["'][^"']+["']''', line):
                self.fail(f'Literal signing password in workflow line {number}')

class NativeLibraries(unittest.TestCase):
    def test_the_native_scorer_supports_16_kb_memory_pages(self):
        text = (REPO / '.github/workflows/build-apk.yml').read_text()
        cmake = re.search(r"cmake \{ arguments ([^}]*)\}", text).group(1)
        self.assertIn("'-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON'", cmake,
                      'Google Play requires 16 KB page support in native libraries of apps targeting API 35+')

class Packaging(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fixture = tempfile.TemporaryDirectory()
        cls.store_password = 'test-only store $! password'
        cls.key_password = 'test-only key $! password'
        cls.keys = {}
        for same in (False, True):
            key = Path(cls.fixture.name) / f'test-{same}.jks'
            env = os.environ.copy()
            env.update(IG_GUARD_TEST_STORE_PASS=cls.store_password,
                       IG_GUARD_TEST_KEY_PASS=cls.store_password if same else cls.key_password)
            subprocess.run(['keytool', '-genkeypair', '-storetype', 'JKS', '-keystore', str(key),
                            '-alias', 'test-only-alias', '-keyalg', 'RSA', '-keysize', '2048',
                            '-validity', '2', '-dname', 'CN=Disposable test key',
                            '-storepass:env', 'IG_GUARD_TEST_STORE_PASS', '-keypass:env', 'IG_GUARD_TEST_KEY_PASS'],
                           env=env, check=True, capture_output=True)
            cls.keys[same] = key.read_bytes()

    @classmethod
    def tearDownClass(cls):
        cls.fixture.cleanup()

    def credentials(self, same=False):
        return dict(zip(SECRETS, (base64.b64encode(self.keys[same]).decode(), self.store_password,
                                  'test-only-alias', self.store_password if same else self.key_password)))

    def package(self, values, ref='refs/heads/main', unsigned=('app-release-unsigned.apk',)):
        workflow = (REPO / '.github/workflows/build-apk.yml').read_text()
        step = re.search(r'      - name: Sign the APK\n(.*?)(?=\n      - name:|\Z)', workflow, re.S).group(1)
        script = '\n'.join(line[10:] for line in step.split('        run: |\n', 1)[1].splitlines())
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            tools = root / 'sdk/build-tools/36.0.0'
            tools.mkdir(parents=True)
            (tools / 'apksigner').write_text('''#!/usr/bin/env python3
from pathlib import Path
import json, os, sys
args = sys.argv[1:]
assert Path(args[args.index('--ks') + 1]).stat().st_size > 0
passwords = [os.environ[args[args.index(flag) + 1].removeprefix('env:')] for flag in ('--ks-pass', '--key-pass')]
Path('observed.json').write_text(json.dumps({'args': args, 'passwords': passwords}))
Path(args[args.index('--out') + 1]).write_bytes(b'signed')
''')
            (tools / 'apksigner').chmod(0o700)
            (root / 'unsigned').mkdir()
            for name in unsigned:
                (root / 'unsigned' / name).write_bytes(b'unsigned')
            env = os.environ.copy()
            for key in SECRETS:
                env.pop(key, None)
            env.update({key: '' for key in SECRETS})
            env['GITHUB_REF'] = ref
            env.update(values)
            env.update(ANDROID_HOME=(root/'sdk').as_posix(), RUNNER_TEMP=temp,
                       GITHUB_OUTPUT=str(root/'output'), GITHUB_STEP_SUMMARY=str(root/'summary'))
            result = subprocess.run(['bash', '-c', script], cwd=root, env=env, capture_output=True, text=True)
            self.last_log = result.stdout + result.stderr
            for key in ('APK_KEYSTORE_BASE64', 'APK_KEYSTORE_PASSWORD', 'APK_KEY_PASSWORD'):
                if values.get(key): self.assertNotIn(values[key], self.last_log)
            observed = json.loads((root/'observed.json').read_text()) if (root/'observed.json').exists() else None
            self.assertEqual(observed is not None, (root/'app/build/outputs/apk/release/app-release.apk').exists())
            output = (root/'output').read_text() if (root/'output').exists() else ''
            return result.returncode, output, observed, not list(root.glob('ig-guard-key.*'))

    def rejected(self, field, value, message):
        values = self.credentials(); values[field] = value
        code, _, observed, removed = self.package(values)
        self.assertNotEqual(0, code)
        self.assertIsNone(observed, 'Invalid credentials must fail before anything is signed')
        self.assertIn(message, self.last_log)
        self.assertTrue(removed)

    def test_missing_secrets_on_main_sign_nothing_and_say_so(self):
        code, output, observed, _ = self.package({})
        self.assertEqual(0, code)
        self.assertNotIn('signed=true', output)
        self.assertIsNone(observed)

    def test_missing_secrets_on_a_release_tag_fail(self):
        code, output, observed, _ = self.package({}, ref='refs/tags/6.0.3')
        self.assertNotEqual(0, code)
        self.assertIsNone(observed)
        self.assertNotIn('signed=true', output)

    def test_exactly_one_unsigned_apk_is_signed(self):
        for unsigned in ((), ('a.apk', 'b.apk')):
            code, output, observed, removed = self.package(self.credentials(), unsigned=unsigned)
            self.assertNotEqual(0, code)
            self.assertIsNone(observed)
            self.assertNotIn('signed=true', output)
            self.assertTrue(removed)

    def test_partial_secrets_fail_before_packaging(self):
        code, _, observed, _ = self.package({'APK_KEY_ALIAS': 'test-only-alias'})
        self.assertNotEqual(0, code)
        self.assertIsNone(observed)

    def test_distinct_passwords_use_temporary_key_and_remove_it(self):
        code, output, observed, removed = self.package(self.credentials())
        self.assertEqual(0, code, self.last_log)
        self.assertIn('signed=true', output)
        self.assertEqual([self.store_password, self.key_password], observed['passwords'])
        self.assertFalse([a for a in observed['args'] if self.store_password in a or self.key_password in a], 'passwords travel only in the environment')
        self.assertEqual('unsigned/app-release-unsigned.apk', observed['args'][-1])
        self.assertTrue(removed)

    def test_one_password_is_supported_for_both_fields(self):
        code, output, _, removed = self.package(self.credentials(same=True))
        self.assertEqual(0, code)
        self.assertIn('signed=true', output)
        self.assertTrue(removed)

    def test_wrong_store_password_is_identified(self):
        self.rejected('APK_KEYSTORE_PASSWORD', 'wrong-test-password', '[SIGNING_STORE]')

    def test_wrong_key_password_is_identified(self):
        self.rejected('APK_KEY_PASSWORD', 'wrong-test-password', '[SIGNING_KEY_PASSWORD]')

    def test_wrong_alias_is_identified(self):
        self.rejected('APK_KEY_ALIAS', 'missing-test-alias', '[SIGNING_ALIAS]')

    def test_invalid_base64_is_identified(self):
        self.rejected('APK_KEYSTORE_BASE64', 'not%base64', '[SIGNING_BASE64]')

    def test_unreadable_file_is_rejected_before_gradle(self):
        self.rejected('APK_KEYSTORE_BASE64', base64.b64encode(b'not a keystore').decode(), '[SIGNING_STORE]')

class LocalRunner(unittest.TestCase):
    def test_copied_sources_from_an_earlier_run_are_removed_and_nothing_else(self):
        script = (REPO / 'tests/run_android.sh').read_text()
        clean = [line for line in script.splitlines() if line.startswith('rm -rf') and 'build_dir' in line]
        self.assertEqual(1, len(clean))
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            stale = [out / 'app/src/test/java/Gone.kt', out / 'Gone.kt', out / 'ui-res/values/gone.xml', out / 'native/risk/gone.cpp']
            kept = [out / 'build/keep.txt', out / 'app/build.gradle', out / 'settings.gradle']
            for path in stale + kept:
                path.parent.mkdir(parents=True, exist_ok=True); path.write_text('x')
            subprocess.run(['bash', '-c', clean[0]], env={**os.environ, 'build_dir': tmp}, check=True)
            self.assertEqual([], [p for p in stale if p.exists()])
            self.assertEqual(kept, [p for p in kept if p.exists()])
        self.assertNotEqual(0, subprocess.run(['bash', '-c', 'build_dir=; ' + clean[0]], capture_output=True).returncode)

    def run_script(self, repo, build_dir):
        return subprocess.run(['bash', str(repo / 'tests/run_android.sh')], capture_output=True, text=True,
                              env={**os.environ, 'IG_GUARD_BUILD_DIR': str(build_dir), 'IG_GUARD_TEST_HOME': str(repo.parent / 'home'),
                                   'GRADLE_BIN': 'true'})

    def test_a_build_dir_that_is_or_contains_the_checkout_is_refused_before_anything_is_deleted(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / 'repo'
            (repo / 'tests').mkdir(parents=True)
            shutil.copyfile(REPO / 'tests/run_android.sh', repo / 'tests/run_android.sh')
            precious = repo / 'app/src/main/Precious.kt'
            precious.parent.mkdir(parents=True)
            precious.write_text('x')
            for build_dir in (repo, str(repo) + '/', repo / 'tests' / '..', repo.parent):
                result = self.run_script(repo, build_dir)
                self.assertNotEqual(0, result.returncode, build_dir)
                self.assertIn('refusing', result.stderr, build_dir)
                self.assertTrue(precious.exists(), build_dir)

    def test_a_build_dir_outside_the_checkout_is_not_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / 'repo'
            (repo / 'tests').mkdir(parents=True)
            shutil.copyfile(REPO / 'tests/run_android.sh', repo / 'tests/run_android.sh')
            self.assertNotIn('refusing', self.run_script(repo, Path(tmp) / 'build').stderr)

class Edition(unittest.TestCase):
    def assemble(self, edition):
        tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, tmp, True)
        env = {**os.environ, 'IG_GUARD_BUILD_DIR': tmp + '/build', 'IG_GUARD_TEST_HOME': tmp + '/home', 'GRADLE_BIN': 'true'}
        env.pop('IG_GUARD_EDITION', None)
        if edition is not None: env['IG_GUARD_EDITION'] = edition
        result = subprocess.run(['bash', str(REPO / 'tests/run_android.sh')], capture_output=True, text=True, env=env)
        return result, Path(tmp) / 'build/app'

    def test_play_leaves_both_capture_services_and_their_config_out(self):
        result, app = self.assemble('play')
        self.assertEqual(0, result.returncode, result.stderr)
        manifest = (app / 'src/main/AndroidManifest.xml').read_text(encoding='utf-8')
        for gone in ('IgNotificationListener', 'IgAccessibilityService', 'BIND_NOTIFICATION_LISTENER_SERVICE', 'android.accessibilityservice'):
            self.assertNotIn(gone, manifest)
        self.assertIn('isMonitoringTool', manifest)
        self.assertFalse((app / 'src/main/res/xml/accessibility_config.xml').exists())
        self.assertIn("'CAPTURE_SERVICES', 'false'", (app / 'build.gradle').read_text(encoding='utf-8'))

    def test_full_is_the_default_and_keeps_both_capture_services(self):
        for edition in (None, 'full'):
            result, app = self.assemble(edition)
            self.assertEqual(0, result.returncode, result.stderr)
            manifest = (app / 'src/main/AndroidManifest.xml').read_text(encoding='utf-8')
            self.assertIn('android:name=".IgNotificationListener"', manifest)
            self.assertIn('android:name=".IgAccessibilityService"', manifest)
            self.assertIn('@xml/accessibility_config', manifest)
            self.assertIn("'CAPTURE_SERVICES', 'true'", (app / 'build.gradle').read_text(encoding='utf-8'))

    def test_an_unknown_edition_fails_the_assembly_and_names_the_valid_values(self):
        result, _ = self.assemble('Play')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('IG_GUARD_EDITION', result.stderr)
        self.assertIn('full or play', result.stderr)

class DependencyVerification(unittest.TestCase):
    def test_the_kotlin_plugin_marker_is_trusted_from_both_repositories_ci_may_use(self):
        text = (REPO / 'gradle/verification-metadata.xml').read_text(encoding='utf-8')
        entry = text.split('<artifact name="org.jetbrains.kotlin.android.gradle.plugin-1.9.23.pom">', 1)[1].split('</artifact>', 1)[0]
        self.assertIn('4c21d6112efaf0324b30a390a002ca7a231eaa6bcdfb34a88af8035a9e869d95', entry)
        self.assertIn('<also-trust value="05afe73ef1f8ff6ae601b56009f633535e179c17f62d79881e84e71b48235092"/>', entry)

    def test_every_dependency_is_pinned_by_sha256_for_local_runs_and_linux_ci(self):
        import xml.etree.ElementTree as ET
        ns = {'v': 'https://schema.gradle.org/dependency-verification'}
        root = ET.parse(REPO / 'gradle/verification-metadata.xml').getroot()
        self.assertEqual('true', root.find('v:configuration/v:verify-metadata', ns).text)
        artifacts = root.findall('v:components/v:component/v:artifact', ns)
        self.assertGreater(len(artifacts), 100)
        self.assertTrue(all(a.find('v:sha256', ns) is not None for a in artifacts))
        names = {a.get('name') for a in artifacts}
        for name in [n for n in names if n.endswith('-windows.jar')]:
            self.assertIn(name.replace('-windows.jar', '-linux.jar'), names)
        self.assertIn("out/'gradle/verification-metadata.xml'", (REPO / 'tests/run_android.sh').read_text())

if __name__ == '__main__': unittest.main()
