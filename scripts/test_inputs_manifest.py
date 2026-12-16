"""Consistency tests for apks/inputs.json and apks/SHA256SUMS (no APKs needed; the synthetic APKs of the
flavor tests go under $WORK_DIR/test-tmp)."""
import copy
import os
import shutil
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), 'lib'))
import config  # noqa: E402
import gen_sha256sums as g  # noqa: E402


class InputsManifestTest(unittest.TestCase):

    def setUp(self):
        self.manifest = g.load()

    def test_manifest_is_valid(self):
        self.assertEqual(g.validate(self.manifest), [])

    def test_sha256sums_matches_manifest(self):
        with open(g.SUMS) as f:
            self.assertEqual(f.read(), g.render(self.manifest),
                             'run scripts/gen_sha256sums.py')

    def test_validate_rejects_bad_entries(self):
        bad = copy.deepcopy(self.manifest)
        bad['inputs'][0]['sha256'] = 'XYZ'
        bad['inputs'][1]['target'] = 'tablet'
        bad['inputs'][2]['id'] = bad['inputs'][0]['id']
        del bad['inputs'][2]['package']
        errors = '\n'.join(g.validate(bad))
        for needle in ('sha256', 'target', 'duplicate id', 'missing package'):
            self.assertIn(needle, errors)


    def test_shealth_flavors_name_manifest_inputs(self):
        ids = {e['id'] for e in self.manifest['inputs']}
        self.assertLessEqual(set(g.SHEALTH_FLAVORS), ids)


class FlavorTest(unittest.TestCase):
    """The Samsung Health build flavor check, on synthetic APKs."""

    def setUp(self):
        base = os.path.join(config.CFG['WORK_DIR'], 'test-tmp')
        os.makedirs(base, exist_ok=True)
        self.dir = tempfile.mkdtemp(prefix='flavor-', dir=base)
        self.addCleanup(shutil.rmtree, self.dir, True)

    def _apk(self, dexes):
        fd, path = tempfile.mkstemp(suffix='.apk', dir=self.dir)
        os.close(fd)
        with zipfile.ZipFile(path, 'w') as z:
            z.writestr('AndroidManifest.xml', b'chinaFinalRelease')  # ignored: not dex
            for name, data in dexes.items():
                z.writestr(name, data)
        return path

    def test_matching_flavor_passes(self):
        apk = self._apk({'classes.dex': b'x prodFinalRelease y', 'classes2.dex': b'prodFinalRelease'})
        self.assertEqual(g.apk_flavors(apk), {'prod'})
        self.assertIsNone(g.flavor_problem(apk, 'prod'))

    def test_china_build_is_rejected_as_international(self):
        apk = self._apk({'classes.dex': b'a', 'classes3.dex': b'chinaFinalRelease'})
        self.assertIn('build flavor is china, expected prod', g.flavor_problem(apk, 'prod'))

    def test_mixed_or_missing_flavor_is_rejected(self):
        mixed = self._apk({'classes.dex': b'prodFinalRelease chinaFinalRelease'})
        self.assertIn('china+prod', g.flavor_problem(mixed, 'china'))
        none = self._apk({'classes.dex': b'nothing here'})
        self.assertIn('no build flavor found', g.flavor_problem(none, 'prod'))


if __name__ == '__main__':
    unittest.main()
