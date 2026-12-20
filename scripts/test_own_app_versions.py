"""Version guard of our own apps: the committed baseline matches the sources, and the rules of
scripts/own_app_versions.py (a changed app needs a higher versionCode, the baseline stays in step)."""
import os
import shutil
import sys
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, 'scripts'))
import own_app_versions as V  # noqa: E402

MANIFEST = '<manifest xmlns:android="x" package="p"\n    android:versionCode="{c}" android:versionName="{n}">\n</manifest>\n'


class CommittedBaseline(unittest.TestCase):
    def test_every_own_app_changed_since_the_baseline_has_a_higher_version_code(self):
        found = V.problems(V.current(), V.load_baseline())
        self.assertEqual([], found, '\n' + '\n'.join(found))

    def test_the_baseline_covers_the_catalogue_own_apps(self):
        self.assertEqual({'bridge-watch', 'bridge-phone'}, set(V.own_apps()))


class Rules(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp(prefix='own-app-versions-')
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        self.write('shm-bridge/app/AndroidManifest.xml', MANIFEST.format(c=5, n='1.0'))
        self.write('shm-bridge/app/src/A.java', 'class A {}\n')
        self.write('shm-bridge/common/src/C.java', 'class C {}\n')

    def write(self, rel, text, newline=None):
        path = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, 'w', encoding='utf-8', newline=newline) as f:
            f.write(text)

    def hash(self):
        return V.source_hash('shm-bridge/app', self.root)

    def test_version_attributes_do_not_change_the_hash(self):
        before = self.hash()
        self.write('shm-bridge/app/AndroidManifest.xml', MANIFEST.format(c=6, n='1.1'))
        self.assertEqual(before, self.hash())
        self.assertEqual(6, V.version_code('shm-bridge/app', self.root))

    def test_line_endings_do_not_change_the_hash(self):
        before = self.hash()
        self.write('shm-bridge/app/src/A.java', 'class A {}\r\n', newline='')
        self.assertEqual(before, self.hash())

    def test_a_source_change_changes_the_hash(self):
        before = self.hash()
        self.write('shm-bridge/app/src/A.java', 'class A { int x; }\n')
        self.assertNotEqual(before, self.hash())

    def test_the_shared_sources_change_the_hash(self):
        before = self.hash()
        self.write('shm-bridge/common/src/C.java', 'class C { int x; }\n')
        self.assertNotEqual(before, self.hash())

    def entry(self, code, digest='h1'):
        return {'a': {'versionCode': code, 'sourceSha256': digest}}

    def test_unchanged_sources_and_version_pass(self):
        self.assertEqual([], V.problems(self.entry(5), self.entry(5)))

    def test_changed_sources_with_the_same_version_code_fail(self):
        found = V.problems(self.entry(5, 'h2'), self.entry(5))
        self.assertEqual(1, len(found))
        self.assertIn('Bump', found[0])
        self.assertIn(V.UPDATE_CMD, found[0])

    def test_changed_sources_with_a_higher_version_code_ask_for_a_new_baseline(self):
        found = V.problems(self.entry(6, 'h2'), self.entry(5))
        self.assertEqual(1, len(found))
        self.assertIn('out of date', found[0])

    def test_a_lower_version_code_fails(self):
        self.assertIn('went down', V.problems(self.entry(4), self.entry(5))[0])

    def test_a_new_or_removed_app_needs_a_baseline_update(self):
        self.assertEqual(1, len(V.problems(self.entry(5), {})))
        self.assertEqual(1, len(V.problems({}, self.entry(5))))


if __name__ == '__main__':
    unittest.main()
