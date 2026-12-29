#!/usr/bin/env python3
"""Upload one file to the NTDA3 QEMU guest over the console, base64 + md5 check."""
import base64
import hashlib
import os
import select
import socket
import sys
import time

SOCK = "/tmp/ntda3-qemu-serial.sock"
LOG = "/Users/wangzitong/git/opensource/Nissan360Gate/validation/qemu-push.log"


def drain(sock, seconds, out):
    end = time.time() + seconds
    while time.time() < end:
        r, _, _ = select.select([sock], [], [], 0.1)
        if not r:
            continue
        try:
            data = sock.recv(65536)
        except OSError:
            return
        if not data:
            return
        out.write(data)
        out.flush()


def main():
    src = sys.argv[1]
    dst = sys.argv[2]
    with open(src, "rb") as f:
        raw = f.read()
    b64 = base64.encodebytes(raw)
    md5 = hashlib.md5(raw).hexdigest()
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.connect(SOCK)
    sock.setblocking(False)
    out = open(LOG, "ab")
    try:
        sock.sendall(b"busybox stty -echo\n")
        drain(sock, 0.4, out)
        cmd = ("busybox base64 -d > " + dst + " <<'N360EOF'\n").encode()
        sock.sendall(cmd)
        # Chunked push while draining echo/output to avoid an output-buffer stall.
        for i in range(0, len(b64), 4096):
            sock.sendall(b64[i:i + 4096])
            drain(sock, 0.02, out)
        sock.sendall(b"N360EOF\n")
        drain(sock, 1.5, out)
        sock.sendall(("busybox stty echo; busybox md5sum " + dst +
                      "; busybox wc -c " + dst + "\n").encode())
        drain(sock, 1.0, out)
    finally:
        out.close()
        sock.close()
    print("local md5", md5, "size", len(raw))


if __name__ == "__main__":
    main()
