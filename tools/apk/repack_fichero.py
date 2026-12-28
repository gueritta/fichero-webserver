#!/usr/bin/env python3
"""Repack the Fichero Studio APK from the AGP-built base + fresh assets + fresh dex.

usage: python3 tools/apk/repack_fichero.py <base.apk> <www-dir> <classes3.dex> <out.apk>
"""
import sys, os, struct, zipfile
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import repack_sign as RS


def main(base, www, dex_path, out_path, key='.signing/key.pem', cert='.signing/cert.der'):
    reps = {}
    for root, _, files in os.walk(www):
        for f in files:
            p = os.path.join(root, f)
            reps['assets/www/' + os.path.relpath(p, www).replace(os.sep, '/')] = open(p, 'rb').read()
    reps['classes3.dex'] = open(dex_path, 'rb').read()

    zin = zipfile.ZipFile(base)
    entries = []
    for i in zin.infolist():
        if i.filename.startswith('assets/www/') or i.filename == 'classes3.dex':
            continue
        entries.append((i.filename, zin.read(i.filename), i.compress_type == 0,
                        i.external_attr, i.date_time))
    for name in sorted(reps):
        entries.append((name, reps[name], False, 0o600 << 16, (2026, 12, 25, 12, 0, 0)))

    raw, cd_off, eocd_off = RS.write_zip(entries)
    eocd = raw[eocd_off:]
    contents = raw[:cd_off]
    cd = raw[cd_off:eocd_off]

    cert_der = open(cert, 'rb').read()
    blocksize = 0
    pair = b''
    for _ in range(10):
        eh = bytearray(eocd)
        struct.pack_into('<I', eh, 16, cd_off)
        sb = RS.build_signer(contents, cd, bytes(eh), cert_der, key)
        pair = RS.u64(4 + len(sb)) + RS.u32(0x7109871a) + sb
        total = 8 + len(pair) + 8 + 16
        if total == blocksize:
            break
        blocksize = total
    block = RS.u64(blocksize - 8) + pair + RS.u64(blocksize - 8) + RS.SIG_MAGIC
    out = bytearray(contents) + block + cd
    eh2 = bytearray(eocd)
    struct.pack_into('<I', eh2, 16, cd_off + blocksize)
    out += eh2
    open(out_path, 'wb').write(bytes(out))
    print('wrote', out_path, len(out))


if __name__ == '__main__':
    main(*sys.argv[1:5])
