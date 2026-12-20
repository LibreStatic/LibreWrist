#!/usr/bin/env python3
"""Guard for the versionCode of our own apps (catalogue outputs built `from.ownApp`).

The patcher skips an own app on the watch when the installed copy has the same versionCode and
signer, so a changed app that keeps its versionCode never reaches the watch. The committed baseline
`patcher-app/own-app-baseline/versions.json` records, per own app, the versionCode and a hash of the
source files that go into its APK (the inputs patcher-app/app/own-code.gradle.kts feeds to javac and
aapt2: `<app>/src`, `<app>/res`, `<app>/AndroidManifest.xml` and `shm-bridge/common/src`, with the
versionCode / versionName attributes left out of the manifest).

    python3 scripts/own_app_versions.py check     # exit 1 when an app changed without a version bump
    python3 scripts/own_app_versions.py update    # rewrite the baseline (after bumping versionCode)

`update` refuses to record changed sources under an unchanged or lower versionCode.
"""
import hashlib
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CATALOGUE = os.path.join(ROOT, 'catalogue', 'catalogue.json')
BASELINE = os.path.join(ROOT, 'patcher-app', 'own-app-baseline', 'versions.json')
COMMON_SRC = 'shm-bridge/common/src'
VERSION_ATTRS = re.compile(r'\s+android:version(?:Code|Name)="[^"]*"')
VERSION_CODE = re.compile(r'android:versionCode="(\d+)"')
UPDATE_CMD = 'python3 scripts/own_app_versions.py update'


def own_apps(root=ROOT):
    """{output id: ownApp directory (repo-relative)} from the catalogue."""
    with open(os.path.join(root, 'catalogue', 'catalogue.json'), encoding='utf-8') as f:
        outputs = json.load(f)['outputs']
    return {o['id']: o['from']['ownApp'] for o in outputs if 'ownApp' in o.get('from', {})}


def source_files(app_dir):
    """Repo-relative paths (sorted, '/'-separated) of the files that make up the app's APK."""
    paths = [app_dir + '/AndroidManifest.xml']
    dirs = [app_dir + '/src', app_dir + '/res', COMMON_SRC]
    return paths, dirs


def _normalised(rel, data):
    text = data.decode('utf-8').replace('\r\n', '\n').replace('\r', '\n')
    if rel.endswith('AndroidManifest.xml'):
        text = VERSION_ATTRS.sub('', text)
    return text.encode('utf-8')


def source_hash(app_dir, root=ROOT):
    files, dirs = source_files(app_dir)
    for d in dirs:
        base = os.path.join(root, d)
        for cur, _, names in os.walk(base):
            for n in names:
                files.append(os.path.relpath(os.path.join(cur, n), root).replace(os.sep, '/'))
    h = hashlib.sha256()
    for rel in sorted(set(files)):
        with open(os.path.join(root, rel), 'rb') as f:
            data = _normalised(rel, f.read())
        h.update(rel.encode() + b'\0' + str(len(data)).encode() + b'\0' + data)
    return h.hexdigest()


def version_code(app_dir, root=ROOT):
    with open(os.path.join(root, app_dir, 'AndroidManifest.xml'), encoding='utf-8') as f:
        m = VERSION_CODE.search(f.read())
    if not m:
        raise SystemExit(f'{app_dir}/AndroidManifest.xml has no android:versionCode')
    return int(m.group(1))


def current(root=ROOT):
    return {oid: {'versionCode': version_code(d, root), 'sourceSha256': source_hash(d, root)}
            for oid, d in sorted(own_apps(root).items())}


def load_baseline(path=BASELINE):
    if not os.path.exists(path):
        return {}
    with open(path, encoding='utf-8') as f:
        return json.load(f)


def problems(now, base):
    """Human-readable problems of [now] against the baseline [base]; empty when fine."""
    out = []
    for oid in sorted(set(now) | set(base)):
        if oid not in base:
            out.append(f'{oid}: not in the baseline. Run `{UPDATE_CMD}`.')
            continue
        if oid not in now:
            out.append(f'{oid}: in the baseline but no longer an own app. Run `{UPDATE_CMD}`.')
            continue
        n, b = now[oid], base[oid]
        changed = n['sourceSha256'] != b['sourceSha256']
        if n['versionCode'] < b['versionCode']:
            out.append(f"{oid}: versionCode went down ({b['versionCode']} -> {n['versionCode']}).")
        elif changed and n['versionCode'] == b['versionCode']:
            out.append(f"{oid}: its sources changed but versionCode is still {n['versionCode']}. Bump "
                       f"android:versionCode (and versionName) in its AndroidManifest.xml, then run `{UPDATE_CMD}`. "
                       'Without a bump the patcher treats the old copy on the device as up to date.')
        elif changed or n['versionCode'] != b['versionCode']:
            out.append(f"{oid}: the baseline is out of date (versionCode {b['versionCode']} -> {n['versionCode']}). "
                       f'Run `{UPDATE_CMD}` and commit patcher-app/own-app-baseline/versions.json.')
    return out


def main(argv):
    cmd = argv[1] if len(argv) > 1 else 'check'
    now, base = current(), load_baseline()
    if cmd == 'check':
        found = problems(now, base)
        for p in found:
            print(p, file=sys.stderr)
        return 1 if found else 0
    if cmd == 'update':
        blocked = [p for p in problems(now, base) if 'still' in p or 'went down' in p]
        if blocked:
            print('\n'.join(blocked), file=sys.stderr)
            return 1
        os.makedirs(os.path.dirname(BASELINE), exist_ok=True)
        with open(BASELINE, 'w', encoding='utf-8') as f:
            json.dump(now, f, indent=2, sort_keys=True)
            f.write('\n')
        return 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == '__main__':
    sys.exit(main(sys.argv))
