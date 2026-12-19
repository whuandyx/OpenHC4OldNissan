"""Windows RFCOMM loopback against only the USB-connected NTDA3 probe."""
import argparse
import ctypes as ct
import re
import socket
import struct
import subprocess
import uuid


def test(addr, channel):
    ws = ct.WinDLL("Ws2_32")
    ws.connect.argtypes = [ct.c_size_t, ct.c_char_p, ct.c_int]
    with socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM) as sock:
        if channel:
            sock.settimeout(8)
            sock.connect((addr, channel))
        else:
            service = uuid.UUID("0000FE35-0000-1000-8000-00805F9B34FB")
            target = struct.pack("<HQ16sI", socket.AF_BLUETOOTH,
                                 int(addr.replace(":", ""), 16), service.bytes_le, 0)
            if ws.connect(sock.fileno(), target, len(target)):
                raise OSError(ws.WSAGetLastError(), "FE35 connect failed")
        print("connected", sock.getpeername()[1], flush=True)
        sock.settimeout(4)
        sock.sendall(b"PING")
        reply = b""
        while len(reply) < 4:
            data = sock.recv(4 - len(reply))
            if not data:
                break
            reply += data
        print("PONG", reply == b"PONG", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--ping", action="store_true")
    args = parser.parse_args()
    proc = subprocess.Popen(["adb", "shell", "am", "instrument", "-w", "-r", "-e",
                             "mode", "bench", "io.github.gcbond.anwprobe/.Probe"],
                            stdout=subprocess.PIPE, text=True)
    for line in proc.stdout:
        match = re.search(r"target=([A-F0-9:]{17})/(\d+)", line)
        if match:
            print("ANW ready", flush=True)
            from sdp import lookup
            for width in [16,128]:
                lookup(match[1], "FE35", width)
            for service in ["FE35", "0100"]:
                lookup(match[1], service)
            for port in ([0] if args.ping else []):
                try:
                    test(match[1], port)
                    break
                except OSError as err:
                    print("direct" if port else "FE35", err.errno, flush=True)
        elif "binder=" in line:
            print(line.strip())
    proc.wait()
