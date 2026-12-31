"""Build the native runtime zip for another Android ABI (x86_64) from Termux packages.

The JavaScript engine (assets/engine.zip) is the same on every ABI, so it is taken from the ARM64 runtime
made by tools/pack.py. Only the native binaries change: they come from Termux's packages for the ABI and are
renamed and patched the same way pack.py does it.

usage: pack_abi.py ABI ARM64_RUNTIME_ZIP TERMUX_ROOT ORT_AAR [LIBOWLASR] OUT_ZIP
  TERMUX_ROOT  the packages extracted with dpkg-deb -x (contains data/data/com.termux/files/usr)
"""
import json, os, sys, zipfile
from pathlib import Path
from elftools.elf.elffile import ELFFile
from elftools.elf.dynamic import DynamicSection
import io

abi, arm, root, aar, *rest = sys.argv[1:]
out = rest[-1]
owlasr = rest[0] if len(rest) == 2 else None
machine = {'x86_64': 'EM_X86_64', 'arm64-v8a': 'EM_AARCH64'}[abi]
prefix = '/data/data/com.termux/files/usr'
usr = Path(root) / prefix.lstrip('/')
oc = usr / 'lib/opencode'

icu = {f'libicu{x}.so.79': f'libicu{x}79.so' for x in ('data', 'uc', 'i18n')}
native = {'bin/bun': 'libbun.so', 'bin/rg': 'librg.so', 'lib/libc++_shared.so': 'libc++_shared.so',
          'lib/libpcre2-8.so': 'libpcre2-8.so', **{'lib/' + k: v for k, v in icu.items()}}
native[str(next(oc.glob('opencode-pty-*')).relative_to(usr))] = 'libocpty.so'
system = {'libc.so', 'libdl.so', 'libm.so', 'liblog.so', 'libandroid.so'}

def check(name, data, allowed):
    e = ELFFile(io.BytesIO(data))
    assert e['e_machine'] == machine, (name, e['e_machine'])
    for s in e.iter_sections():
        if isinstance(s, DynamicSection):
            for t in s.iter_tags():
                if t.entry.d_tag == 'DT_NEEDED':
                    assert t.needed in allowed or t.needed in system, (name, t.needed)
                if t.entry.d_tag in ('DT_RUNPATH', 'DT_RPATH'):
                    assert prefix not in (getattr(t, 'runpath', '') or getattr(t, 'rpath', '')), name
    assert prefix.encode() + b'/lib\0' not in data, name

lib = f'lib/{abi}/'
with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED, compresslevel=4) as z, zipfile.ZipFile(arm) as a:
    for src, dest in native.items():
        data = (usr / src).read_bytes()
        for old, new in {**icu, prefix + '/lib': '$ORIGIN'}.items():
            data = data.replace(old.encode() + b'\0', new.encode().ljust(len(old) + 1, b'\0'))
        check(dest, data, set(native.values()))
        info = zipfile.ZipInfo(lib + dest, (2026, 1, 1, 0, 0, 0))
        info.external_attr = 0o100755 << 16
        info.compress_type = zipfile.ZIP_DEFLATED
        z.writestr(info, data)
    with zipfile.ZipFile(aar) as ort:
        for n in ('libonnxruntime.so', 'libonnxruntime4j_jni.so'):
            z.writestr(lib + n, ort.read(f'jni/{abi}/{n}'))
    if owlasr:
        data = Path(owlasr).read_bytes()
        check('libowlasr.so', data, set())
        z.writestr(lib + 'libowlasr.so', data)
    for f in a.infolist():
        if f.filename.startswith('assets/') and f.filename != 'assets/versions.json':
            z.writestr(f, a.read(f), compress_type=zipfile.ZIP_STORED if f.filename.endswith('.zip') else zipfile.ZIP_DEFLATED)
    versions = json.loads(a.read('assets/versions.json'))
    versions['abi'] = abi
    versions['opencode-pty'] = os.environ.get('OPENCODE_PTY_VERSION', 'termux')
    z.writestr('assets/versions.json', json.dumps(versions, indent=2))
print('runtime for', abi, 'written to', out)
