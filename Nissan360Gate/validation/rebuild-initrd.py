#!/usr/bin/env python3
"""Build validation/initrd-n360.gz from the stock initrd + initrd-payload.

The stock archive is not edited. This only changes a validation copy.
"""
import gzip
import pathlib

ROOT = pathlib.Path(__file__).resolve().parent
ORIG = ROOT.parent.parent / 'NTDA3-QEMU' / 'input-ramdisk.gz'
PAYLOAD = ROOT / 'initrd-payload'
OUT = ROOT / 'initrd-n360.gz'


def main():
    b = gzip.decompress(ORIG.read_bytes())
    i = 0
    entries = []
    trailer = None
    while True:
        assert b[i:i + 6] == b'070701'
        f = [int(b[i + 6 + j * 8:i + 6 + (j + 1) * 8], 16) for j in range(13)]
        ns = f[11]
        name = b[i + 110:i + 110 + ns - 1].decode()
        dstart = (i + 110 + ns + 3) & ~3
        data = b[dstart:dstart + f[6]]
        if name == 'TRAILER!!!':
            trailer = b[i:]
            break
        entries.append((f, name, data))
        i = (dstart + f[6] + 3) & ~3

    new_rc = (PAYLOAD / 'init.rc').read_bytes()

    def rec(fields, name, data):
        fs = list(fields)
        fs[6] = len(data)
        fs[11] = len(name) + 1
        fs[12] = 0
        hdr = b'070701' + b''.join(('%08x' % x).encode() for x in fs)
        payload = hdr + name.encode() + b'\0'
        payload += b'\0' * ((-len(payload)) % 4)
        payload += data + b'\0' * ((-len(data)) % 4)
        return payload

    out = bytearray()
    for f, name, data in entries:
        if name == 'init.rc':
            data = new_rc
        out += rec(f, name, data)

    nextino = [5000]

    def add(name, mode, data):
        nextino[0] += 1
        f = [nextino[0], mode, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0]
        return rec(f, name, data)

    out += add('n360', 0o40755, b'')
    for p in sorted((PAYLOAD / 'n360').iterdir()):
        if p.is_file():
            out += add('n360/' + p.name, 0o100644, p.read_bytes())
    out += trailer
    out += b'\0' * ((-len(out)) % 512)
    with open(OUT, 'wb') as fh:
        gz = gzip.GzipFile(filename='', mode='wb', fileobj=fh, mtime=0)
        gz.write(bytes(out))
        gz.close()
    print('wrote', OUT, OUT.stat().st_size)


if __name__ == '__main__':
    main()
