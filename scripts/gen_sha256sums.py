#!/usr/bin/env python3
"""Generate apks/SHA256SUMS from apks/inputs.json (the canonical inputs manifest).

Usage:
  scripts/gen_sha256sums.py          rewrite apks/SHA256SUMS
  scripts/gen_sha256sums.py --check  exit 1 if apks/SHA256SUMS is out of date
  scripts/gen_sha256sums.py --verify-apks
                                     also compare package/version of the APKs present in
                                     APKS_DIR with the manifest (needs aapt2), and the build
                                     flavor of the Samsung Health inputs
  scripts/gen_sha256sums.py --expect-flavor APK prod|china
                                     exit 1 unless the Samsung Health APK is that build flavor
"""
import json
import os
import re
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MANIFEST = os.path.join(ROOT, 'apks', 'inputs.json')
SUMS = os.path.join(ROOT, 'apks', 'SHA256SUMS')

REQUIRED = ('id', 'file', 'sha256', 'package', 'versionName', 'versionCode', 'minSdk',
            'abis', 'dpi', 'format', 'target', 'role', 'obtain')
TARGETS = ('phone', 'watch')
ROLES = ('patched', 'installed-stock')

# Samsung Health ships the international and the China app under the same package, signing key and
# version scheme; only the product flavor of the build tells them apart. Its dex code carries the
# flavor in the build variant name ("prodFinalRelease" or "chinaFinalRelease"). A China build pinned
# as the international input makes every sign-in ask for a China account (issue #62), and the
# patterns still apply, so the inputs are checked against the flavor they must be. Kept out of
# inputs.json because the catalogue copies its inputs with a closed key set.
SHEALTH_FLAVORS = {'shealth-phone': 'prod', 'shealth-phone-cn': 'china'}
_FLAVOR_RE = re.compile(rb'(prod|china)FinalRelease')


def load(path=MANIFEST):
    with open(path) as f:
        return json.load(f)


def validate(manifest):
    """Return a list of problems (empty when the manifest is valid)."""
    errors = []
    ids, files = set(), set()
    for i, e in enumerate(manifest.get('inputs', [])):
        where = e.get('id', '#%d' % i)
        for k in REQUIRED:
            if k not in e:
                errors.append('%s: missing %s' % (where, k))
        if not re.fullmatch(r'[0-9a-f]{64}', str(e.get('sha256', ''))):
            errors.append('%s: sha256 is not 64 lowercase hex chars' % where)
        if e.get('target') not in TARGETS:
            errors.append('%s: target must be one of %s' % (where, TARGETS))
        if e.get('role') not in ROLES:
            errors.append('%s: role must be one of %s' % (where, ROLES))
        if e.get('format') != 'apk':
            errors.append('%s: only plain APKs are supported (format "apk")' % where)
        if not isinstance(e.get('versionCode'), int):
            errors.append('%s: versionCode must be an integer' % where)
        if e.get('id') in ids:
            errors.append('%s: duplicate id' % where)
        if e.get('file') in files:
            errors.append('%s: duplicate file' % where)
        ids.add(e.get('id'))
        files.add(e.get('file'))
    return errors


def render(manifest):
    return ''.join('%s  %s\n' % (e['sha256'], e['file']) for e in manifest['inputs'])


def apk_flavors(path):
    """The Samsung Health build flavors named in the dex code of the APK (a set, empty if none)."""
    found = set()
    with zipfile.ZipFile(path) as z:
        for name in z.namelist():
            if re.fullmatch(r'classes\d*\.dex', name):
                found.update(m.decode() for m in _FLAVOR_RE.findall(z.read(name)))
    return found


def flavor_problem(path, expected):
    """None when the APK is exactly the expected build flavor, else a description of the mismatch."""
    found = apk_flavors(path)
    if found == {expected}:
        return None
    if not found:
        return '%s: no build flavor found, expected %s' % (os.path.basename(path), expected)
    return '%s: build flavor is %s, expected %s' % (
        os.path.basename(path), '+'.join(sorted(found)), expected)


def verify_apks(manifest, apks_dir, aapt2):
    """Compare the badging of the APKs present in apks_dir with the manifest."""
    errors = []
    for e in manifest['inputs']:
        path = os.path.join(apks_dir, e['file'])
        if not os.path.isfile(path):
            continue
        out = subprocess.run([aapt2, 'dump', 'badging', path], capture_output=True,
                             text=True, check=True).stdout
        m = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", out)
        if not m:
            errors.append('%s: cannot read badging' % e['file'])
            continue
        got = (m.group(1), int(m.group(2)), m.group(3))
        want = (e['package'], e['versionCode'], e['versionName'])
        if got != want:
            errors.append('%s: APK is %s, manifest says %s' % (e['file'], got, want))
        flavor = SHEALTH_FLAVORS.get(e['id'])
        if flavor:
            problem = flavor_problem(path, flavor)
            if problem:
                errors.append(problem)
    return errors


def main(argv):
    if argv[:1] == ['--expect-flavor']:
        if len(argv) != 3 or argv[2] not in set(SHEALTH_FLAVORS.values()):
            sys.exit('usage: gen_sha256sums.py --expect-flavor APK prod|china')
        problem = flavor_problem(argv[1], argv[2])
        if problem:
            sys.exit(problem)
        return
    manifest = load()
    errors = validate(manifest)
    if errors:
        sys.exit('apks/inputs.json is invalid:\n  ' + '\n  '.join(errors))
    text = render(manifest)
    if '--verify-apks' in argv:
        sdk = os.environ.get('ANDROID_HOME', os.path.expanduser('~/Android/Sdk'))
        bt = os.environ.get('BUILD_TOOLS_VERSION', '36.0.0')
        apks_dir = os.environ.get('APKS_DIR', os.path.join(ROOT, 'apks'))
        errors = verify_apks(manifest, apks_dir, os.path.join(sdk, 'build-tools', bt, 'aapt2'))
        if errors:
            sys.exit('\n'.join(errors))
    if '--check' in argv:
        with open(SUMS) as f:
            if f.read() != text:
                sys.exit('apks/SHA256SUMS is out of date; run scripts/gen_sha256sums.py')
        return
    with open(SUMS, 'w') as f:
        f.write(text)


if __name__ == '__main__':
    main(sys.argv[1:])
