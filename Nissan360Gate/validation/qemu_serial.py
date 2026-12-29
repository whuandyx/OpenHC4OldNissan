#!/usr/bin/env python3
"""Send command lines to the NTDA3 QEMU serial console and capture replies."""
import socket
import sys
import time

SOCK = "/tmp/ntda3-qemu-serial.sock"
OUT = "/Users/wangzitong/git/opensource/Nissan360Gate/validation/serial-read.log"


def main() -> int:
    args = sys.argv[1:]
    wait = 3.0
    if args and args[0] == "--wait":
        wait = float(args[1])
        args = args[2:]
    commands = args
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(0.2)
    sock.connect(SOCK)
    sock.setblocking(False)
    buf = b""

    def drain(seconds: float) -> None:
        nonlocal buf
        end = time.time() + seconds
        while time.time() < end:
            try:
                data = sock.recv(65536)
            except BlockingIOError:
                time.sleep(0.05)
                continue
            except socket.error:
                break
            if not data:
                break
            buf += data
        with open(OUT, "ab") as f:
            f.write(buf)
        sys.stdout.buffer.write(buf)
        sys.stdout.buffer.flush()
        buf = b""

    drain(0.3)
    for command in commands:
        for byte in (command + "\r").encode():
            sock.sendall(bytes([byte]))
            time.sleep(0.004)
        drain(0.6)
    drain(wait)
    sock.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
