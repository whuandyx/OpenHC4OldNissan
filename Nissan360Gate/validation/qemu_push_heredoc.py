#!/usr/bin/env python3
"""Paced serial uploader for the NTDA3 QEMU console (heredoc + base64)."""
import base64
import hashlib
import socket
import sys
import threading
import time

SOCK = "/tmp/ntda3-qemu-serial.sock"


class Console:
    def __init__(self):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.connect(SOCK)
        self.sock.settimeout(0.5)
        self.buf = bytearray()
        self.lock = threading.Lock()
        self.stop = False
        self.thread = threading.Thread(target=self._reader, daemon=True)
        self.thread.start()

    def _reader(self):
        while not self.stop:
            try:
                d = self.sock.recv(65536)
            except socket.timeout:
                continue
            except OSError:
                break
            if not d:
                break
            with self.lock:
                self.buf.extend(d)

    def text_since(self, n):
        with self.lock:
            return bytes(self.buf[n:])

    def size(self):
        with self.lock:
            return len(self.buf)

    def send_slow(self, data, delay):
        for b in data:
            self.sock.sendall(bytes([b]))
            if delay > 0:
                time.sleep(delay)

    def wait(self, sec):
        time.sleep(sec)

    def close(self):
        self.stop = True
        try:
            self.sock.close()
        except OSError:
            pass


def main():
    src, dst = sys.argv[1], sys.argv[2]
    delay = float(sys.argv[3]) if len(sys.argv) > 3 else 0.001
    raw = open(src, "rb").read()
    enc = base64.encodebytes(raw)
    md5 = hashlib.md5(raw).hexdigest()
    c = Console()
    started = time.time()
    try:
        c.send_slow(b"busybox stty -echo\r", 0.002)
        c.wait(0.3)
        c.send_slow(("busybox base64 -d > " + dst + " <<'N360EOF'\r").encode(), delay)
        c.send_slow(enc, delay)
        c.send_slow(b"N360EOF\r", delay)
        c.wait(1.0)
        n = c.size()
        c.send_slow(("busybox stty echo; busybox md5sum " + dst + "; busybox wc -c " + dst + "\r").encode(), 0.002)
        c.wait(1.0)
        tail = c.text_since(n).decode("utf-8", "replace").replace("\r", "\n")
    finally:
        c.close()
    print("local md5", md5, "size", len(raw), "elapsed", round(time.time() - started, 1))
    print(tail[-1200:])


if __name__ == "__main__":
    main()
