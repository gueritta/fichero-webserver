#!/usr/bin/env python3
"""
Repack an APK's assets/www + re-sign with APK Signature Scheme v2.

Preserves ZIP_STORED entries (resources.arsc, pngs...) with 4-byte alignment,
keeps the original entry order, and re-signs with `root/../.signing/key.pem`.

APK v2 (verified against the AGP-produced original APK):
  sections  = [contents(0..signing-block-start), central-dir, eocd]
  digest    = sha256(0x5a || u32(nchunks) || concat(per-chunk sha256(0xa5 || u32(len) || chunk)))
              with 1MB chunks, taken over the three sections in APK order,
              and the EOCD's "central dir offset" field replaced by the
              signing-block start offset when hashing.
  signed_data = lp(digests_seq) || lp(lp(cert_der)) || lp(attrs_seq)
      digests_seq = lp(u32(alg) || lp(digest))
  signer   = lp(signed_data) || lp(lp(u32(alg) || lp(sig))) || lp(spki)
  v2value  = lp(lp(signer))
  pair     = u64(len(v2value)+4) || u32(0x7109871a) || v2value
  block    = u64(blocksize-8) || pair || u64(blocksize-8) || "APK Sig Block 42"
"""
import struct, zipfile, hashlib, subprocess, sys, os

CHUNK = 1024 * 1024
ALG = 0x0103
SIG_MAGIC = b'APK Sig Block 42'


def u32(n):
    return struct.pack('<I', n & 0xffffffff)


def u64(n):
    return struct.pack('<Q', n & 0xffffffffffffffff)


def lp(b):
    return u32(len(b)) + b


def chunked_digest(sections):
    """sections: list of bytes, in APK order. One digest over all chunks."""
    chunks = []
    for sec in sections:
        for i in range(0, len(sec), CHUNK):
            chunks.append(sec[i:i + CHUNK])
        if len(sec) == 0:
            chunks.append(b'')
    ds = [hashlib.sha256(b'\xa5' + u32(len(c)) + c).digest() for c in chunks]
    return hashlib.sha256(b'\x5a' + u32(len(ds)) + b''.join(ds)).digest()


def rsa_sign(data, key_pem):
    p = subprocess.run(['openssl', 'dgst', '-sha256', '-sign', key_pem],
                       input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if p.returncode:
        raise RuntimeError(p.stderr.decode())
    return p.stdout


def spki(cert_der):
    """SubjectPublicKeyInfo DER.

    NB: on this OpenSSL build `x509 -pubkey -outform DER` still emits PEM, so
    we pipe the PEM key through `pkey -pubin -outform DER` to get real DER.
    """
    p = subprocess.run(['openssl', 'x509', '-inform', 'DER', '-pubkey', '-noout'],
                       input=cert_der, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if p.returncode:
        raise RuntimeError(p.stderr.decode())
    p2 = subprocess.run(['openssl', 'pkey', '-pubin', '-outform', 'DER'],
                        input=p.stdout, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if p2.returncode:
        raise RuntimeError(p2.stderr.decode())
    return p2.stdout


def build_signer(contents, cd, eocd_bytes, cert_der, key_pem):
    digest = chunked_digest([contents, cd, eocd_bytes])
    digests_seq = lp(u32(ALG) + lp(digest))
    signed_data = lp(digests_seq) + lp(lp(cert_der)) + lp(b'')
    sig = rsa_sign(signed_data, key_pem)
    signatures = lp(u32(ALG) + lp(sig))
    signer = lp(signed_data) + lp(signatures) + lp(spki(cert_der))
    return lp(lp(signer))


def write_zip(entries):
    out = bytearray()
    cd_entries = []
    for name, data, stored, ext_attr, dt in entries:
        name_b = name.encode('utf-8')
        crc = zipfile.crc32(data) & 0xffffffff
        if stored:
            comp = data
            method = 0
            extra = b'\x00' * ((-(len(out) + 30 + len(name_b))) % 4)
        else:
            co = zipfile._get_compressor(zipfile.ZIP_DEFLATED, None)
            comp = co.compress(data) + co.flush()
            method = 8
            extra = b''
        lh = struct.pack('<IHHHHHIIIHH',
                         0x04034b50, 20, 0, method, dt[1], dt[0],
                         crc, len(comp), len(data), len(name_b), len(extra))
        off = len(out)
        out += lh + name_b + extra + comp
        cd_entries.append((name_b, method, crc, len(comp), len(data), off, ext_attr, dt))
    cd_off = len(out)
    for name_b, method, crc, csz, usz, off, ext_attr, dt in cd_entries:
        out += struct.pack('<IHHHHHHIIIHHHHHII',
                           0x02014b50, 0x031e, 20, 0, method, dt[1], dt[0],
                           crc, csz, usz, len(name_b), 0, 0, 0, 0, ext_attr, off) + name_b
    eocd_off = len(out)
    n = len(cd_entries)
    out += struct.pack('<IHHHHIIH', 0x06054b50, 0, 0, n, n, len(out) - cd_off, cd_off, 0)
    return bytes(out), cd_off, eocd_off


def repack_sign(apk_in, www_dir, key_pem, cert_der, apk_out):
    zin = zipfile.ZipFile(apk_in)
    replacements = {}
    for root, _, files in os.walk(www_dir):
        for f in files:
            p = os.path.join(root, f)
            arc = 'assets/www/' + os.path.relpath(p, www_dir).replace(os.sep, '/')
            replacements[arc] = open(p, 'rb').read()

    entries = []
    for i in zin.infolist():
        if i.filename.startswith('assets/www/'):
            continue
        entries.append((i.filename, zin.read(i.filename),
                        i.compress_type == 0, i.external_attr, i.date_time))
    for name in sorted(replacements):
        entries.append((name, replacements[name], False, 0o600 << 16, (2026, 12, 25, 12, 0, 0)))

    raw, cd_off, eocd_off = write_zip(entries)
    eocd = raw[eocd_off:]
    contents = raw[:cd_off]
    cd = raw[cd_off:eocd_off]

    blocksize = 0
    for _ in range(10):
        eocd_for_hash = bytearray(eocd)
        # spec: treat the CD-offset field as the signing block start (= cd_off + blocksize)
        struct.pack_into('<I', eocd_for_hash, 16, cd_off)
        # NOTE: block start == cd_off in the new file (block is inserted just before the CD)
        signer_blob = build_signer(contents, cd, bytes(eocd_for_hash), cert_der, key_pem)
        pair = u64(4 + len(signer_blob)) + u32(0x7109871a) + signer_blob
        total = 8 + len(pair) + 8 + 16
        if total == blocksize:
            break
        blocksize = total

    block = u64(blocksize - 8) + pair + u64(blocksize - 8) + SIG_MAGIC
    out = bytearray(contents)
    out += block
    out += cd
    eocd_final = bytearray(eocd)
    struct.pack_into('<I', eocd_final, 16, cd_off + blocksize)
    out += eocd_final
    open(apk_out, 'wb').write(out)
    print('wrote', apk_out, len(out), 'bytes; entries', len(entries), 'block', blocksize)
    return out


if __name__ == '__main__':
    apk_in, www_dir, key_pem, cert_der, apk_out = sys.argv[1:6]
    repack_sign(apk_in, www_dir, key_pem, open(cert_der, 'rb').read(), apk_out)
