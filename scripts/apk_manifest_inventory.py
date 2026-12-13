#!/usr/bin/env python3
"""Inventory of an Android manifest: requested and declared permissions, exported components and
the permissions that guard them, as a stable, sorted text that can be diffed against a committed
baseline.

Input is either an APK (its binary manifest is read with `aapt2 dump xmltree`) or a manifest XML
file, for example the merged manifest AGP writes under app/build/intermediates. In an XML file,
elements marked tools:node="remove" / "removeAll" are honoured the way the manifest merger would
apply them, so a source manifest gives the same inventory as the merged one.

The package name is replaced by ${applicationId} in permission names, authorities and actions
(the values the manifest derives from the applicationId); component class names stay literal.

Usage:
  scripts/apk_manifest_inventory.py dump <apk|manifest.xml> [--aapt2 PATH]
  scripts/apk_manifest_inventory.py check --baseline FILE <apk|manifest.xml> [--aapt2 PATH]

`check` exits 1 and prints a unified diff when the inventory differs from the baseline. To accept
an intended change, regenerate the baseline with `dump` and commit it together with the change.
aapt2 is taken from --aapt2, $AAPT2, or the newest $ANDROID_HOME/build-tools/*/aapt2.
"""
import argparse
import difflib
import glob
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

ANDROID_NS = 'http://schemas.android.com/apk/res/android'
TOOLS_NS = 'http://schemas.android.com/tools'
PLACEHOLDER = '${applicationId}'

COMPONENTS = ('activity', 'activity-alias', 'service', 'receiver', 'provider')
PERMISSION_REQUESTS = ('uses-permission', 'uses-permission-sdk-23', 'uses-permission-sdk-m')
APPLICATION_FLAGS = ('debuggable', 'testOnly', 'allowBackup', 'usesCleartextTraffic')

PROTECTION_BASE = {0: 'normal', 1: 'dangerous', 2: 'signature', 3: 'signatureOrSystem', 4: 'internal'}
PROTECTION_FLAGS = {
    0x10: 'privileged', 0x20: 'development', 0x40: 'appop', 0x80: 'pre23', 0x100: 'installer',
    0x200: 'verifier', 0x400: 'preinstalled', 0x800: 'setup', 0x1000: 'instant', 0x2000: 'runtime',
    0x4000: 'oem', 0x8000: 'vendorPrivileged', 0x10000: 'textClassifier', 0x20000: 'configurator',
    0x40000: 'incidentReportApprover', 0x80000: 'appPredictor', 0x100000: 'companion',
    0x200000: 'retailDemo', 0x400000: 'recents', 0x800000: 'role', 0x1000000: 'knownSigner',
    0x2000000: 'module',
}
PROTECTION_BY_NAME = {v: k for k, v in PROTECTION_BASE.items()}
PROTECTION_BY_NAME.update({v: k for k, v in PROTECTION_FLAGS.items()})
PROTECTION_BY_NAME['system'] = 0x10  # legacy alias of privileged


class InventoryError(Exception):
    pass


# ---------------------------------------------------------------------------------------------
# Input: aapt2 xmltree -> ElementTree


_ELEM = re.compile(r'^(\s*)E: (\S+)')
_ATTR = re.compile(r'^(\s*)A: (?:(\S+?):)?([A-Za-z_][\w.-]*)(?:\(0x[0-9a-fA-F]+\))?=(.*)$')


def _aapt2_value(raw):
    """Value of an aapt2 xmltree attribute as the manifest XML would spell it."""
    raw = raw.strip()
    m = re.match(r'^"(.*)" \(Raw: ".*"\)$', raw) or re.match(r'^"(.*)"$', raw)
    if m:
        return m.group(1)
    m = re.match(r'^\(type 0x([0-9a-fA-F]+)\)0x([0-9a-fA-F]+)$', raw)
    if m:
        kind, val = int(m.group(1), 16), int(m.group(2), 16)
        if kind == 0x12:  # TYPE_INT_BOOLEAN
            return 'true' if val else 'false'
        return str(val)
    if re.match(r'^0x[0-9a-fA-F]+$', raw):
        return str(int(raw, 16))
    return raw  # true / false / decimal / @0x7f... references


def parse_xmltree(text):
    """Builds an ElementTree root from `aapt2 dump xmltree` output. Nesting comes from the
    indentation (a child is indented deeper than its parent; aapt2 does not always use exactly
    two spaces per level)."""
    root = None
    stack = []  # (indent, element)
    for line in text.splitlines():
        m = _ELEM.match(line)
        if m:
            indent = len(m.group(1))
            elem = ET.Element(m.group(2))
            while stack and stack[-1][0] >= indent:
                stack.pop()
            if stack:
                stack[-1][1].append(elem)
            elif root is None:
                root = elem
            else:
                raise InventoryError('aapt2 output has more than one root element')
            stack.append((indent, elem))
            continue
        m = _ATTR.match(line)
        if m and stack:
            indent, ns, name, raw = len(m.group(1)), m.group(2), m.group(3), m.group(4)
            while stack and stack[-1][0] >= indent:
                stack.pop()
            if not stack:
                raise InventoryError(f'attribute outside an element: {line.strip()}')
            key = f'{{{ns}}}{name}' if ns else name
            stack[-1][1].set(key, _aapt2_value(raw))
    if root is None or root.tag != 'manifest':
        raise InventoryError('no <manifest> element in the aapt2 output')
    return root


def find_aapt2(explicit=None):
    if explicit:
        return explicit
    if os.environ.get('AAPT2'):
        return os.environ['AAPT2']
    sdk = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
    if sdk:
        def version_key(path):
            v = os.path.basename(os.path.dirname(path))
            return [int(p) if p.isdigit() else -1 for p in re.split(r'[.-]', v)]
        found = sorted(glob.glob(os.path.join(sdk, 'build-tools', '*', 'aapt2')), key=version_key)
        if found:
            return found[-1]
    raise InventoryError('aapt2 not found: pass --aapt2, or set AAPT2 or ANDROID_HOME')


def load_manifest(path, aapt2=None):
    """Root <manifest> element of an APK or a manifest XML file."""
    if not os.path.isfile(path):
        raise InventoryError(f'no such file: {path}')
    if path.endswith('.apk'):
        tool = find_aapt2(aapt2)
        r = subprocess.run([tool, 'dump', 'xmltree', '--file', 'AndroidManifest.xml', path],
                           capture_output=True, text=True)
        if r.returncode != 0 or not r.stdout.strip():
            raise InventoryError(f'aapt2 could not read the manifest of {path}: {r.stderr.strip()}')
        return parse_xmltree(r.stdout)
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError as e:
        raise InventoryError(f'{path}: {e}') from None
    if root.tag != 'manifest':
        raise InventoryError(f'{path}: root element is <{root.tag}>, not <manifest>')
    apply_tools_removals(root)
    return root


# ---------------------------------------------------------------------------------------------
# tools:node removals (only relevant for XML input that has not been through the merger)


def _a(elem, name):
    return elem.get(f'{{{ANDROID_NS}}}{name}')


def apply_tools_removals(root):
    """Drops elements the manifest merger would drop: tools:node="remove" removes every element
    with the same tag and android:name in the same parent (and itself); tools:node="removeAll"
    removes every element with that tag in the same parent."""
    node_attr = f'{{{TOOLS_NS}}}node'
    for parent in list(root.iter()):
        children = list(parent)
        drop = set()
        for child in children:
            mode = child.get(node_attr)
            if mode == 'remove':
                drop.update(id(c) for c in children
                            if c.tag == child.tag and _a(c, 'name') == _a(child, 'name'))
            elif mode == 'removeAll':
                drop.update(id(c) for c in children if c.tag == child.tag)
        for child in children:
            if id(child) in drop:
                parent.remove(child)


# ---------------------------------------------------------------------------------------------
# Inventory


def _protection(value):
    if value is None:
        return 'normal'
    if re.fullmatch(r'\d+', value):
        bits = int(value)
    else:
        bits = 0
        for part in value.split('|'):
            part = part.strip()
            if part not in PROTECTION_BY_NAME:
                return value  # unknown spelling: keep it verbatim
            bits |= PROTECTION_BY_NAME[part]
    names = [PROTECTION_BASE.get(bits & 0xf, f'0x{bits & 0xf:x}')]
    rest = bits & ~0xf
    for flag, name in sorted(PROTECTION_FLAGS.items()):
        if rest & flag:
            names.append(name)
            rest &= ~flag
    if rest:
        names.append(f'0x{rest:x}')
    return '|'.join(names)


def _permission_flags(value):
    """android:usesPermissionFlags as a number (the APK stores the number, XML the flag names)."""
    if re.fullmatch(r'\d+', value):
        return value
    names = {'neverForLocation': 0x10000}
    try:
        return str(sum(names[p.strip()] for p in value.split('|')))
    except KeyError:
        return value


def _qualify(name, package):
    if name and package and name.startswith('.'):
        return package + name
    if name and package and '.' not in name:
        return f'{package}.{name}'
    return name


def _is_true(value):
    return value is not None and value.lower() == 'true'


def _exported(elem):
    """Effective android:exported: the explicit value, else the platform default (true for an
    activity/service/receiver with an intent filter, false otherwise; providers default to false
    from targetSdk 17)."""
    explicit = _a(elem, 'exported')
    if explicit is not None:
        return _is_true(explicit)
    if elem.tag == 'provider':
        return False
    return elem.find('intent-filter') is not None


def inventory(root):
    """Sorted inventory lines of a <manifest> element."""
    package = root.get('package') or ''

    def norm(value):
        if value is None:
            return None
        if not package:
            return value
        # Whole package only: "a.b" matches "a.b.X" and "a.b", not "a.bc".
        return re.sub(re.escape(package) + r'(?=[.]|$)', lambda _: PLACEHOLDER, value)

    lines = []
    for tag in PERMISSION_REQUESTS:
        for e in root.findall(tag):
            name = _a(e, 'name')
            if not name:
                continue
            parts = [tag, norm(name)]
            if _a(e, 'maxSdkVersion') is not None:
                parts.append(f'maxSdk={_a(e, "maxSdkVersion")}')
            if _a(e, 'usesPermissionFlags') is not None:
                parts.append(f'flags={_permission_flags(_a(e, "usesPermissionFlags"))}')
            lines.append(' '.join(parts))
    for e in root.findall('permission'):
        name = _a(e, 'name')
        if name:
            lines.append(f'permission {norm(name)} protection={_protection(_a(e, "protectionLevel"))}')

    app = root.find('application')
    if app is not None:
        flags = [f'{f}={_a(app, f)}' for f in APPLICATION_FLAGS if _a(app, f) is not None]
        if _a(app, 'permission'):
            flags.append(f'permission={norm(_a(app, "permission"))}')
        lines.append(' '.join(['application'] + flags))
        for e in app:
            if e.tag not in COMPONENTS or not _exported(e):
                continue
            # Class names are code, not derived from the applicationId: kept literal.
            parts = [f'exported {e.tag}', _qualify(_a(e, 'name'), package)]
            if e.tag == 'activity-alias' and _a(e, 'targetActivity'):
                parts.append(f'target={_qualify(_a(e, "targetActivity"), package)}')
            parts.append(f'permission={norm(_a(e, "permission")) or app_permission(app, norm)}')
            if e.tag == 'provider':
                for key in ('readPermission', 'writePermission', 'authorities', 'grantUriPermissions'):
                    if _a(e, key) is not None:
                        parts.append(f'{key}={norm(_a(e, key))}')
            if _a(e, 'enabled') is not None and not _is_true(_a(e, 'enabled')):
                parts.append('enabled=false')
            actions = sorted({norm(_a(a, 'name')) for f in e.findall('intent-filter')
                              for a in f.findall('action') if _a(a, 'name')})
            if actions:
                parts.append('actions=' + ','.join(actions))
            lines.append(' '.join(parts))
    return sorted(lines)


def app_permission(app, norm):
    """Components without their own android:permission inherit the application's one."""
    return norm(_a(app, 'permission')) or '-'


def render(lines):
    return ''.join(line + '\n' for line in lines)


# ---------------------------------------------------------------------------------------------
# CLI


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    sub = ap.add_subparsers(dest='cmd', required=True)
    d = sub.add_parser('dump', help='print the inventory')
    d.add_argument('input', help='APK or manifest XML')
    d.add_argument('--aapt2', help='aapt2 binary (APK input only)')
    c = sub.add_parser('check', help='compare the inventory with a baseline file')
    c.add_argument('input', help='APK or manifest XML')
    c.add_argument('--baseline', required=True, help='committed baseline (output of dump)')
    c.add_argument('--aapt2', help='aapt2 binary (APK input only)')
    args = ap.parse_args(argv)

    try:
        current = render(inventory(load_manifest(args.input, args.aapt2)))
    except InventoryError as e:
        print(f'error: {e}', file=sys.stderr)
        return 2
    if args.cmd == 'dump':
        sys.stdout.write(current)
        return 0
    try:
        with open(args.baseline, encoding='utf-8') as f:
            expected = f.read()
    except OSError as e:
        print(f'error: cannot read baseline: {e}', file=sys.stderr)
        return 2
    if expected == current:
        print(f'manifest inventory matches {args.baseline}')
        return 0
    sys.stdout.writelines(difflib.unified_diff(
        expected.splitlines(keepends=True), current.splitlines(keepends=True),
        fromfile=args.baseline, tofile=args.input))
    print(f'error: the manifest inventory of {args.input} differs from {args.baseline}. If the '
          f'change is intended, regenerate the baseline with `scripts/apk_manifest_inventory.py '
          f'dump {args.input} > {args.baseline}` and commit it with the change.', file=sys.stderr)
    return 1


if __name__ == '__main__':
    sys.exit(main())
