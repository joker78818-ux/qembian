#!/usr/bin/env bash
# Every relative markdown link in docs/, models/, personalities/, platform/ and CLAUDE.md resolves.
#   tests/docs-links.sh      (exit 1 and the broken links listed)
# Code is stripped before looking for links: fenced blocks and inline spans are full of `vt[+0x10](2)` and
# friends, and bare C call notation (isa[0x1c](msg)) reads like a link too. Links into an evidence/
# directory are skipped: those are local build logs, deliberately not committed (CLAUDE.md).
cd "$(dirname "$0")/.."
python3 - <<'PY'
import os, re, sys
bad = 0
files = ['CLAUDE.md'] + [os.path.join(d, f) for top in ('docs', 'models', 'personalities', 'platform')
                         for d, _, fs in os.walk(top) for f in fs if f.endswith('.md')]
for p in files:
    t = open(p, encoding='utf-8', errors='replace').read()
    t = re.sub(r'```.*?```', '', t, flags=re.S)
    t = re.sub(r'~~~.*?~~~', '', t, flags=re.S)
    t = re.sub(r'`[^`]*`', '', t, flags=re.S)
    t = re.sub(r'[A-Za-z_]\w*\[[^\]]*\]\([^)]*\)', '', t)   # C call notation: vt[+0x10](2), isa[0x1c](msg)
    for m in re.finditer(r'\]\(([^)#\s]+)(#[^)]*)?\)', t):
        tgt = m.group(1)
        if re.match(r'^[a-z]+:', tgt) or tgt.startswith('/'):
            continue
        if 'evidence' in tgt.split('/'):
            continue
        if not os.path.exists(os.path.normpath(os.path.join(os.path.dirname(p), tgt))):
            print('%s: broken link %s' % (p, tgt)); bad += 1
print('%d broken link(s) in %d files' % (bad, len(files)))
sys.exit(1 if bad else 0)
PY
