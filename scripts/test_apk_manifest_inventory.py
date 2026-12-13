"""Tests of scripts/apk_manifest_inventory.py: aapt2 xmltree parsing, manifest XML parsing with
tools:node removals, the inventory rules (maxSdk, exported defaults, guarding permissions,
package normalisation), the dump / check commands and the committed baselines. No SDK needed:
the aapt2 output is canned."""
import io
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, 'scripts'))
import apk_manifest_inventory as M  # noqa: E402

BASELINES = os.path.join(ROOT, 'patcher-app', 'manifest-baseline')
AN = 'http://schemas.android.com/apk/res/android'

# Shape of `aapt2 dump xmltree --file AndroidManifest.xml` (build-tools 37): uneven indentation
# under <queries>, typed and plain values, references.
XMLTREE = f'''N: android={AN} (line=2)
  E: manifest (line=2)
    A: {AN}:versionCode(0x0101021b)=45
    A: package="org.example.app" (Raw: "org.example.app")
    A: platformBuildVersionCode=37
      E: uses-sdk (line=7)
        A: {AN}:minSdkVersion(0x0101020c)=31
      E: uses-permission (line=11)
        A: {AN}:name(0x01010003)="android.permission.INTERNET" (Raw: "android.permission.INTERNET")
      E: uses-permission (line=12)
        A: {AN}:name(0x01010003)="android.permission.WRITE_EXTERNAL_STORAGE" (Raw: "android.permission.WRITE_EXTERNAL_STORAGE")
        A: {AN}:maxSdkVersion(0x01010271)=(type 0x10)0x1c
      E: uses-permission (line=13)
        A: {AN}:name(0x01010003)="android.permission.BLUETOOTH_SCAN" (Raw: "android.permission.BLUETOOTH_SCAN")
        A: {AN}:usesPermissionFlags(0x01010645)=0x00010000
      E: queries (line=27)
          E: package (line=33)
            A: {AN}:name(0x01010003)="com.example.other" (Raw: "com.example.other")
      E: permission (line=61)
        A: {AN}:name(0x01010003)="org.example.app.PRIVATE" (Raw: "org.example.app.PRIVATE")
        A: {AN}:protectionLevel(0x01010009)=0x00000012
      E: uses-permission (line=65)
        A: {AN}:name(0x01010003)="org.example.app.PRIVATE" (Raw: "org.example.app.PRIVATE")
      E: application (line=69)
        A: {AN}:label(0x01010001)=@0x7f0f0049
        A: {AN}:allowBackup(0x01010280)=(type 0x12)0xffffffff
          E: activity (line=80)
            A: {AN}:name(0x01010003)="org.example.app.MainActivity" (Raw: "org.example.app.MainActivity")
            A: {AN}:exported(0x01010010)=true
              E: intent-filter (line=85)
                  E: action (line=86)
                    A: {AN}:name(0x01010003)="android.intent.action.MAIN" (Raw: "android.intent.action.MAIN")
          E: service (line=91)
            A: {AN}:name(0x01010003)="org.example.app.JobService" (Raw: "org.example.app.JobService")
            A: {AN}:permission(0x01010006)="android.permission.BIND_JOB_SERVICE" (Raw: "android.permission.BIND_JOB_SERVICE")
            A: {AN}:exported(0x01010010)=false
          E: service (line=95)
            A: {AN}:name(0x01010003)="org.example.app.Guide" (Raw: "org.example.app.Guide")
            A: {AN}:permission(0x01010006)="android.permission.BIND_ACCESSIBILITY_SERVICE" (Raw: "android.permission.BIND_ACCESSIBILITY_SERVICE")
            A: {AN}:exported(0x01010010)=(type 0x12)0xffffffff
              E: intent-filter (line=97)
                  E: action (line=98)
                    A: {AN}:name(0x01010003)="android.accessibilityservice.AccessibilityService" (Raw: "android.accessibilityservice.AccessibilityService")
          E: provider (line=182)
            A: {AN}:name(0x01010003)="org.example.app.Link" (Raw: "org.example.app.Link")
            A: {AN}:exported(0x01010010)=true
            A: {AN}:authorities(0x01010018)="org.example.app.link" (Raw: "org.example.app.link")
            A: {AN}:readPermission(0x01010007)="org.example.app.PRIVATE" (Raw: "org.example.app.PRIVATE")
'''

# The same manifest as the merger would write it (source-level spellings).
XML = f'''<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="{AN}" package="org.example.app" android:versionCode="45">
    <uses-sdk android:minSdkVersion="31" />
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE" android:maxSdkVersion="28" />
    <uses-permission android:name="android.permission.BLUETOOTH_SCAN" android:usesPermissionFlags="neverForLocation" />
    <queries><package android:name="com.example.other" /></queries>
    <permission android:name="org.example.app.PRIVATE" android:protectionLevel="signature|privileged" />
    <uses-permission android:name="org.example.app.PRIVATE" />
    <application android:label="@string/app_name" android:allowBackup="true">
        <activity android:name=".MainActivity" android:exported="true">
            <intent-filter><action android:name="android.intent.action.MAIN" /></intent-filter>
        </activity>
        <service android:name=".JobService" android:permission="android.permission.BIND_JOB_SERVICE"
            android:exported="false" />
        <service android:name="org.example.app.Guide" android:exported="true"
            android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
            <intent-filter><action android:name="android.accessibilityservice.AccessibilityService" /></intent-filter>
        </service>
        <provider android:name=".Link" android:exported="true" android:authorities="org.example.app.link"
            android:readPermission="org.example.app.PRIVATE" />
    </application>
</manifest>
'''

EXPECTED = [
    'application allowBackup=true',
    'exported activity org.example.app.MainActivity permission=- actions=android.intent.action.MAIN',
    'exported provider org.example.app.Link permission=- readPermission=${applicationId}.PRIVATE '
    'authorities=${applicationId}.link',
    'exported service org.example.app.Guide permission=android.permission.BIND_ACCESSIBILITY_SERVICE '
    'actions=android.accessibilityservice.AccessibilityService',
    'permission ${applicationId}.PRIVATE protection=signature|privileged',
    'uses-permission ${applicationId}.PRIVATE',
    'uses-permission android.permission.BLUETOOTH_SCAN flags=65536',
    'uses-permission android.permission.INTERNET',
    'uses-permission android.permission.WRITE_EXTERNAL_STORAGE maxSdk=28',
]


def xml_inventory(text):
    root = M.ET.fromstring(text)
    M.apply_tools_removals(root)
    return M.inventory(root)


def manifest(body, app='', package='org.example.app'):
    return (f'<manifest xmlns:android="{AN}" xmlns:tools="http://schemas.android.com/tools" '
            f'package="{package}">{body}<application>{app}</application></manifest>')


class Aapt2Parsing(unittest.TestCase):
    def test_xmltree_inventory(self):
        self.assertEqual(M.inventory(M.parse_xmltree(XMLTREE)), EXPECTED)

    def test_xml_gives_the_same_inventory_as_the_apk(self):
        self.assertEqual(xml_inventory(XML), EXPECTED)

    def test_nesting_follows_indentation(self):
        root = M.parse_xmltree(XMLTREE)
        self.assertEqual(root.find('queries/package').get(f'{{{AN}}}name'), 'com.example.other')
        self.assertIsNone(root.find('package'))
        self.assertEqual(len(root.findall('application/service')), 2)

    def test_values(self):
        self.assertEqual(M._aapt2_value('"a b" (Raw: "a b")'), 'a b')
        self.assertEqual(M._aapt2_value('(type 0x12)0xffffffff'), 'true')
        self.assertEqual(M._aapt2_value('(type 0x12)0x0'), 'false')
        self.assertEqual(M._aapt2_value('(type 0x10)0x1c'), '28')
        self.assertEqual(M._aapt2_value('0x00000002'), '2')
        self.assertEqual(M._aapt2_value('true'), 'true')
        self.assertEqual(M._aapt2_value('@0x7f0f0049'), '@0x7f0f0049')

    def test_rejects_output_without_manifest(self):
        with self.assertRaises(M.InventoryError):
            M.parse_xmltree('N: android=x (line=1)\n  E: application (line=2)\n')


class Rules(unittest.TestCase):
    def test_tools_remove_drops_the_permission(self):
        body = ('<uses-permission android:name="android.permission.READ_PHONE_STATE" />'
                '<uses-permission android:name="android.permission.READ_PHONE_STATE" tools:node="remove" />'
                '<uses-permission android:name="android.permission.INTERNET" />')
        self.assertEqual(xml_inventory(manifest(body)),
                         ['application', 'uses-permission android.permission.INTERNET'])

    def test_tools_remove_all(self):
        body = ('<uses-permission android:name="android.permission.A" />'
                '<uses-permission android:name="android.permission.B" />'
                '<uses-permission tools:node="removeAll" />'
                '<permission android:name="org.example.app.P" />')
        self.assertEqual(xml_inventory(manifest(body)),
                         ['application', 'permission ${applicationId}.P protection=normal'])

    def test_tools_remove_drops_a_component(self):
        app = ('<service android:name="x.Guide" android:exported="true" />'
               '<service android:name="x.Guide" tools:node="remove" />')
        self.assertEqual(xml_inventory(manifest('', app)), ['application'])

    def test_max_sdk_is_part_of_the_line(self):
        body = '<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />'
        self.assertIn('uses-permission android.permission.BLUETOOTH maxSdk=30', xml_inventory(manifest(body)))

    def test_sdk23_permissions_are_listed_separately(self):
        body = '<uses-permission-sdk-23 android:name="android.permission.CAMERA" />'
        self.assertIn('uses-permission-sdk-23 android.permission.CAMERA', xml_inventory(manifest(body)))

    def test_exported_defaults(self):
        app = ('<receiver android:name=".Implicit"><intent-filter>'
               '<action android:name="org.example.app.GO" /></intent-filter></receiver>'
               '<receiver android:name=".Plain" />'
               '<provider android:name=".Prov" android:authorities="a" />'
               '<activity android:name=".Hidden" android:exported="false"><intent-filter>'
               '<action android:name="x" /></intent-filter></activity>')
        self.assertEqual(xml_inventory(manifest('', app)), [
            'application',
            'exported receiver org.example.app.Implicit permission=- actions=${applicationId}.GO',
        ])

    def test_components_inherit_the_application_permission_and_report_disabled(self):
        text = (f'<manifest xmlns:android="{AN}" package="p.q"><application android:permission="p.q.P">'
                '<service android:name="Svc" android:exported="true" android:enabled="false" />'
                '</application></manifest>')
        self.assertEqual(xml_inventory(text), [
            'application permission=${applicationId}.P',
            'exported service p.q.Svc permission=${applicationId}.P enabled=false',
        ])

    def test_only_the_whole_package_is_normalised(self):
        body = ('<uses-permission android:name="org.example.app.P" />'
                '<uses-permission android:name="org.example.apps.Q" />')
        self.assertEqual(xml_inventory(manifest(body)), [
            'application', 'uses-permission ${applicationId}.P', 'uses-permission org.example.apps.Q'])

    def test_protection_levels(self):
        self.assertEqual(M._protection(None), 'normal')
        self.assertEqual(M._protection('2'), 'signature')
        self.assertEqual(M._protection('signature'), 'signature')
        self.assertEqual(M._protection('18'), 'signature|privileged')
        self.assertEqual(M._protection('signature|privileged'), 'signature|privileged')
        self.assertEqual(M._protection('dangerous'), 'dangerous')
        self.assertEqual(M._protection('weird|thing'), 'weird|thing')

    def test_package_is_normalised_but_class_names_are_not(self):
        regular = xml_inventory(XML)
        noguide = xml_inventory(XML.replace('package="org.example.app"', 'package="org.example.app.ng"')
                                .replace('"org.example.app.PRIVATE"', '"org.example.app.ng.PRIVATE"')
                                .replace('"org.example.app.link"', '"org.example.app.ng.link"')
                                .replace('android:name=".', 'android:name="org.example.app.'))
        self.assertEqual(regular, noguide)


class Commands(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.xml = os.path.join(self.tmp.name, 'AndroidManifest.xml')
        with open(self.xml, 'w') as f:
            f.write(XML)
        self.baseline = os.path.join(self.tmp.name, 'baseline.txt')

    def run_main(self, *argv):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            rc = M.main(list(argv))
        return rc, out.getvalue(), err.getvalue()

    def test_dump_then_check_round_trip(self):
        rc, out, _ = self.run_main('dump', self.xml)
        self.assertEqual(rc, 0)
        self.assertEqual(out, ''.join(line + '\n' for line in EXPECTED))
        with open(self.baseline, 'w') as f:
            f.write(out)
        rc, out, _ = self.run_main('check', '--baseline', self.baseline, self.xml)
        self.assertEqual(rc, 0)
        self.assertIn('matches', out)

    def test_check_fails_on_an_added_permission(self):
        with open(self.baseline, 'w') as f:
            f.write(''.join(line + '\n' for line in EXPECTED))
        with open(self.xml, 'w') as f:
            f.write(XML.replace('<uses-sdk', '<uses-permission android:name="android.permission.CAMERA" /><uses-sdk'))
        rc, out, err = self.run_main('check', '--baseline', self.baseline, self.xml)
        self.assertEqual(rc, 1)
        self.assertIn('+uses-permission android.permission.CAMERA', out)
        self.assertIn('regenerate the baseline', err)

    def test_check_fails_on_a_newly_exported_component(self):
        with open(self.baseline, 'w') as f:
            f.write(''.join(line + '\n' for line in EXPECTED))
        with open(self.xml, 'w') as f:
            f.write(XML.replace('android:exported="false"', 'android:exported="true"'))
        rc, out, _ = self.run_main('check', '--baseline', self.baseline, self.xml)
        self.assertEqual(rc, 1)
        self.assertIn('+exported service org.example.app.JobService permission=android.permission.BIND_JOB_SERVICE', out)

    def test_missing_inputs_are_errors(self):
        rc, _, err = self.run_main('check', '--baseline', self.baseline, self.xml)
        self.assertEqual(rc, 2)
        self.assertIn('baseline', err)
        rc, _, err = self.run_main('dump', os.path.join(self.tmp.name, 'none.xml'))
        self.assertEqual(rc, 2)

    def test_apk_input_uses_aapt2(self):
        apk = os.path.join(self.tmp.name, 'app.apk')
        open(apk, 'wb').close()
        done = mock.Mock(returncode=0, stdout=XMLTREE, stderr='')
        with mock.patch.object(M.subprocess, 'run', return_value=done) as run:
            rc, out, _ = self.run_main('dump', '--aapt2', '/sdk/aapt2', apk)
        self.assertEqual(rc, 0)
        self.assertEqual(run.call_args[0][0], ['/sdk/aapt2', 'dump', 'xmltree', '--file', 'AndroidManifest.xml', apk])
        self.assertEqual(out.splitlines(), EXPECTED)

    def test_aapt2_failure_is_an_error(self):
        apk = os.path.join(self.tmp.name, 'app.apk')
        open(apk, 'wb').close()
        failed = mock.Mock(returncode=1, stdout='', stderr='bad apk')
        with mock.patch.object(M.subprocess, 'run', return_value=failed):
            rc, _, err = self.run_main('dump', '--aapt2', '/sdk/aapt2', apk)
        self.assertEqual(rc, 2)
        self.assertIn('bad apk', err)

    def test_find_aapt2_prefers_the_newest_build_tools(self):
        for v in ('9.0.0', '36.0.0', '37.0.0', '36.1.0'):
            d = os.path.join(self.tmp.name, 'build-tools', v)
            os.makedirs(d)
            open(os.path.join(d, 'aapt2'), 'w').close()
        with mock.patch.dict(os.environ, {'ANDROID_HOME': self.tmp.name}, clear=False):
            os.environ.pop('AAPT2', None)
            self.assertTrue(M.find_aapt2().endswith(os.path.join('37.0.0', 'aapt2')))


class CommittedBaselines(unittest.TestCase):
    NAMES = ('regular', 'noguide', 'guide', 'bridge-phone', 'bridge-watch')
    GUIDE_SERVICE = ('exported service io.openshm.patcher.device.guide.GuideAccessibilityService '
                     'permission=android.permission.BIND_ACCESSIBILITY_SERVICE '
                     'actions=android.accessibilityservice.AccessibilityService')

    def read(self, name):
        with open(os.path.join(BASELINES, f'{name}.txt'), encoding='utf-8') as f:
            return f.read()

    def test_baselines_are_present_sorted_and_normalised(self):
        for name in self.NAMES:
            text = self.read(name)
            lines = text.splitlines()
            self.assertTrue(lines, name)
            self.assertTrue(text.endswith('\n'), name)
            self.assertEqual(lines, sorted(lines), name)
            self.assertNotIn('io.openshm.patcher.DYNAMIC', text, name)

    def test_regular_and_noguide_declare_no_accessibility_service(self):
        # The default and .noguide builds never declare one (since 0.12.0): they read no other app's screen.
        for name in ('regular', 'noguide'):
            self.assertNotIn('accessibility', self.read(name).lower(), name)

    def test_guide_declares_exactly_the_tic_service(self):
        # The opt-in .guide build (-Pguide) declares Tic's service and nothing else about accessibility.
        lines = [line for line in self.read('guide').splitlines() if 'accessibility' in line.lower()]
        self.assertEqual([self.GUIDE_SERVICE], lines)

    def test_guide_differs_from_regular_only_by_the_tic_service(self):
        regular = set(self.read('regular').splitlines())
        guide = set(self.read('guide').splitlines())
        self.assertEqual({self.GUIDE_SERVICE}, guide - regular)
        self.assertEqual(set(), regular - guide)

    def test_app_baselines_drop_the_implied_legacy_permissions(self):
        for name in ('regular', 'noguide', 'guide'):
            text = self.read(name)
            requested = {line.split()[1] for line in text.splitlines() if line.startswith('uses-permission')}
            for perm in ('READ_PHONE_STATE', 'READ_EXTERNAL_STORAGE', 'WRITE_EXTERNAL_STORAGE'):
                self.assertNotIn(f'android.permission.{perm}', requested, f'{name}: {perm}')


if __name__ == '__main__':
    unittest.main()
