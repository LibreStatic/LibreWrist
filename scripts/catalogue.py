#!/usr/bin/env python3
"""Maintain and sign the patch catalogue (catalogue/catalogue.json).

  catalogue.py check        validate the catalogue (schema, profile/pattern references, every
                            op and argument, inputs in sync with apks/inputs.json); exit 1 on
                            problems
  catalogue.py sync-inputs  copy the "inputs" of apks/inputs.json into the catalogue
  catalogue.py genkey       create the signing key ($CATALOGUE_KEY, ECDSA P-256, PKCS#8 PEM,
                            mode 600; refuses to overwrite) and write catalogue/catalogue.pub
  catalogue.py sign         serial += 1 (unless --no-bump), rewrite catalogue.json in the
                            canonical format and write catalogue/catalogue.json.sig (DER ECDSA,
                            P-256 / SHA-256: verifiable with SHA256withECDSA on Android).
                            First prints the privilege diff against the previously signed
                            catalogue (--previous FILE, default: the committed catalogue at git
                            HEAD): new or widened grants, new apps and outputs, new manifest
                            permissions, optional patterns that are newly on by default, patterns
                            made required. A non-empty diff needs --ack-privileges.
  catalogue.py verify       check catalogue.json.sig against catalogue.pub

The catalogue is published and signed; it holds data for the engine's closed op vocabulary,
not engine code. Some ops carry smali text that ends up in the patched vendor APKs, so the
signing key is the trust anchor: review the diff before signing. Uses the openssl CLI.
"""
import argparse
import json
import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
# gen_sha256sums lives next to this file; appended AFTER ROOT so that scripts/superpatcher.py
# never shadows the superpatcher package.
sys.path.append(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, 'scripts', 'lib'))

import config  # noqa: E402
import gen_sha256sums  # noqa: E402
from superpatcher import patterns as P  # noqa: E402

CAT_DIR = os.path.join(ROOT, 'catalogue')
CATALOGUE = os.path.join(CAT_DIR, 'catalogue.json')
SIG = os.path.join(CAT_DIR, 'catalogue.json.sig')
PUB = os.path.join(CAT_DIR, 'catalogue.pub')


def render(cat):
    """Canonical text of the catalogue: indent 2, key order preserved, trailing newline."""
    return json.dumps(cat, indent=2, ensure_ascii=False) + '\n'


def load_raw(path=CATALOGUE):
    with open(path, encoding='utf-8') as f:
        return json.load(f, object_pairs_hook=P.no_duplicate_keys)


def write_catalogue(cat, path=CATALOGUE):
    with open(path, 'w', encoding='utf-8') as f:
        f.write(render(cat))


def problems(path=CATALOGUE, inputs_path=gen_sha256sums.MANIFEST):
    """Every problem of the catalogue at `path` (empty list = fine)."""
    try:
        cat = load_raw(path)
    except (OSError, ValueError) as e:
        return [f'cannot read {path}: {e}']
    out = P.validate_catalogue(cat)
    if out:
        return out
    manifest = gen_sha256sums.load(inputs_path)
    if cat['inputs'] != manifest['inputs']:
        out.append(f'inputs differ from {os.path.relpath(inputs_path, ROOT)} '
                   '(run scripts/catalogue.py sync-inputs)')
    return out


def cmd_check(args):
    found = problems(args.catalogue)
    for p in found:
        print('catalogue: ' + p, file=sys.stderr)
    if found:
        return 1
    cat = load_raw(args.catalogue)
    print(f'catalogue OK: serial {cat["serial"]}, {len(cat["patterns"])} patterns, '
          f'{len(cat["profiles"])} profiles')
    return 0


def cmd_sync_inputs(args):
    cat = load_raw(args.catalogue)
    cat['inputs'] = gen_sha256sums.load()['inputs']
    write_catalogue(cat, args.catalogue)
    print(f'inputs synced ({len(cat["inputs"])})')
    return 0


def openssl(*argv, **kw):
    try:
        return subprocess.run(['openssl', *argv], check=True, capture_output=True, **kw)
    except FileNotFoundError:
        raise SystemExit('openssl not found')
    except subprocess.CalledProcessError as e:
        raise SystemExit('openssl %s failed: %s' % (argv[0], e.stderr.decode(errors='replace')))


def cmd_genkey(args):
    key = args.key
    if os.path.exists(key):
        raise SystemExit(f'refusing to overwrite {key}')
    os.makedirs(os.path.dirname(key), exist_ok=True)
    ec = openssl('ecparam', '-name', 'prime256v1', '-genkey', '-noout').stdout
    pem = openssl('pkcs8', '-topk8', '-nocrypt', input=ec).stdout
    fd = os.open(key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'wb') as f:
        f.write(pem)
    os.chmod(key, 0o600)
    pub = openssl('pkey', '-pubout', '-in', key).stdout
    with open(args.pub, 'wb') as f:
        f.write(pub)
    print(f'key: {key} (keep it private)\npublic key: {args.pub}')
    return 0


def sign_file(path, key, sig):
    openssl('dgst', '-sha256', '-sign', key, '-out', sig, path)


def verify_file(path, pub, sig):
    """True if `sig` is a valid signature of `path` under public key `pub`."""
    try:
        r = subprocess.run(['openssl', 'dgst', '-sha256', '-verify', pub, '-signature', sig, path],
                           capture_output=True)
    except FileNotFoundError:
        raise SystemExit('openssl not found')
    return r.returncode == 0


_GRANT_META = ('kind', 'optional', 'note', 'why', 'forApp')
_PERMISSION_TAGS = ('uses-permission', 'permission')


def _grant_text(g):
    fields = ', '.join(f'{k}={v}' for k, v in g.items() if k not in _GRANT_META)
    return f'{g["kind"]}({fields})' if fields else g['kind']


def _grant_key(g):
    return json.dumps({k: v for k, v in g.items() if k not in ('optional', 'note', 'why', 'forApp')},
                      sort_keys=True)


def _manifest_permissions(cat):
    """(tag, android:name) -> first pattern id, for every manifestAddChild that declares or
    requests a permission."""
    out = {}
    for pid, p in (cat.get('patterns') or {}).items():
        for step in p.get('ops') or ():
            if isinstance(step, dict) and step.get('op') == 'manifestAddChild' and \
                    step.get('tag') in _PERMISSION_TAGS:
                name = (step.get('attrs') or {}).get('android:name', '?')
                out.setdefault((step['tag'], name), pid)
    return out


def privilege_diff(old, new):
    """What `new` lets the apps do that `old` did not, one line each (empty = nothing).
    `old` None means there is no previous catalogue: everything counts as new."""
    old = old or {}
    lines = []
    old_grants = old.get('grants') or {}
    for out, grants in (new.get('grants') or {}).items():
        before = {_grant_key(g): g for g in old_grants.get(out) or ()}
        for g in grants:
            prev = before.get(_grant_key(g))
            if prev is None:
                scope = f' (for app {g["forApp"]})' if 'forApp' in g else ''
                lines.append(f'grant {out}: new {_grant_text(g)}{scope}')
            elif 'forApp' in prev and prev.get('forApp') != g.get('forApp'):
                now = f'app {g["forApp"]}' if 'forApp' in g else 'the whole output'
                lines.append(f'grant {out}: {_grant_text(g)} widened from app {prev["forApp"]} to {now}')
    old_outputs = {o.get('id'): o for o in old.get('outputs') or ()}
    for o in new.get('outputs') or ():
        prev = old_outputs.get(o['id'])
        if prev is None:
            lines.append(f'output {o["id"]}: new ({o["device"]}, {o["package"]})')
        elif prev.get('package') != o['package'] or prev.get('device') != o['device']:
            lines.append(f'output {o["id"]}: now {o["device"]} {o["package"]} '
                         f'(was {prev.get("device")} {prev.get("package")})')
    old_apps = {a.get('id'): a for a in old.get('apps') or ()}
    for a in new.get('apps') or ():
        prev = old_apps.get(a['id'])
        if prev is None:
            lines.append(f'app {a["id"]}: new ({"optional" if a["optional"] else "required"})')
        elif prev.get('optional') and not a['optional']:
            lines.append(f'app {a["id"]}: now required')
    old_patterns = old.get('patterns') or {}
    for pid, p in (new.get('patterns') or {}).items():
        prev = old_patterns.get(pid)
        on = p['optional'] and not p.get('offByDefault', False)
        if on and prev is None:
            lines.append(f'pattern {pid}: new optional pattern, on by default')
        elif on and prev.get('offByDefault', False):
            lines.append(f'pattern {pid}: now on by default')
        if prev is not None and prev.get('optional') and not p['optional']:
            lines.append(f'pattern {pid}: now required (users can no longer switch it off)')
    old_stock = {(st.get('device'), st.get('package')): st for st in old.get('stockAppsToDisable') or ()}
    for st in new.get('stockAppsToDisable') or ():
        prev = old_stock.get((st.get('device'), st.get('package')))
        if prev is None:
            lines.append(f'stock app {st["device"]} {st["package"]}: newly disabled'
                         f' ({"optional" if st.get("optional") else "required"})')
        elif prev.get('optional') and not st.get('optional'):
            lines.append(f'stock app {st["device"]} {st["package"]}: disabling now required')
    old_perms = _manifest_permissions(old)
    for (tag, name), pid in _manifest_permissions(new).items():
        if (tag, name) not in old_perms:
            lines.append(f'pattern {pid}: adds <{tag} android:name="{name}">')
    return lines


def previous_catalogue(path):
    """The catalogue as committed at git HEAD (the last signed one), or None."""
    d = os.path.dirname(os.path.abspath(path))
    try:
        top = subprocess.run(['git', '-C', d, 'rev-parse', '--show-toplevel'], check=True,
                             capture_output=True, text=True).stdout.strip()
        rel = os.path.relpath(os.path.abspath(path), top)
        text = subprocess.run(['git', '-C', top, 'show', f'HEAD:{rel}'], check=True,
                              capture_output=True).stdout.decode('utf-8')
    except (OSError, subprocess.CalledProcessError, UnicodeDecodeError):
        return None
    try:
        return json.loads(text, object_pairs_hook=P.no_duplicate_keys)
    except ValueError:
        return None


def cmd_sign(args):
    if not os.path.exists(args.key):
        raise SystemExit(f'missing signing key {args.key} (scripts/catalogue.py genkey)')
    found = problems(args.catalogue)
    if found:
        raise SystemExit('refusing to sign an invalid catalogue:\n  ' + '\n  '.join(found))
    cat = load_raw(args.catalogue)
    if args.previous:
        previous, source = load_raw(args.previous), args.previous
    else:
        previous, source = previous_catalogue(args.catalogue), 'git HEAD'
    if previous is None:
        print('privilege diff: no previously signed catalogue found; everything counts as new')
    diff = privilege_diff(previous, cat)
    if diff:
        print(f'privilege diff against {source} ({len(diff)}):')
        for line in diff:
            print('  ' + line)
        if not args.ack_privileges:
            raise SystemExit('refusing to sign: review the privilege diff above, then sign again '
                             'with --ack-privileges')
    else:
        print(f'privilege diff against {source}: none')
    if not args.no_bump:
        cat['serial'] += 1
    write_catalogue(cat, args.catalogue)
    sign_file(args.catalogue, args.key, args.sig)
    print(f'signed: serial {cat["serial"]} -> {args.sig}')
    return 0


def cmd_verify(args):
    if verify_file(args.catalogue, args.pub, args.sig):
        print('signature OK')
        return 0
    print('signature INVALID', file=sys.stderr)
    return 1


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    ap.add_argument('--catalogue', default=CATALOGUE, help='catalogue file')
    ap.add_argument('--key', default=config.CFG['CATALOGUE_KEY'], help='private key (PEM)')
    ap.add_argument('--pub', default=PUB, help='public key (PEM)')
    ap.add_argument('--sig', default=None, help='signature file (default: <catalogue>.sig)')
    sub = ap.add_subparsers(dest='cmd', required=True)
    sub.add_parser('check')
    sub.add_parser('sync-inputs')
    sub.add_parser('genkey')
    s = sub.add_parser('sign')
    s.add_argument('--no-bump', action='store_true', help='keep the serial')
    s.add_argument('--previous', default=None,
                   help='catalogue to compare privileges with (default: the one at git HEAD)')
    s.add_argument('--ack-privileges', action='store_true',
                   help='sign even though the privilege diff is not empty (after reviewing it)')
    sub.add_parser('verify')
    args = ap.parse_args(argv)
    args.sig = args.sig or args.catalogue + '.sig'
    return {'check': cmd_check, 'sync-inputs': cmd_sync_inputs, 'genkey': cmd_genkey,
            'sign': cmd_sign, 'verify': cmd_verify}[args.cmd](args)


if __name__ == '__main__':
    sys.exit(main())
