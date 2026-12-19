"""Bench test only. ADB supplies heartbeat; only a local Tk label changes."""
import argparse
import multiprocessing as mp
import subprocess
import time

from ntda3_window_sim import Display


def heartbeat(tx, transport, stall):
    with tx:
        if transport is None:
            while True:
                tx.send(time.monotonic())
                time.sleep(120 if stall else .2)
        # Bounded even if the host disappears. No writes or privileged commands.
        command = "i=0; while [ $i -lt 60 ]; do echo ping; sleep 1; i=$((i+1)); done"
        with subprocess.Popen(["adb", "-t", transport, "shell", command],
                              stdout=subprocess.PIPE) as proc:
            try:
                for line in proc.stdout:
                    if line.strip() == b"ping":
                        tx.send(time.monotonic())
            finally:
                if proc.poll() is None:
                    proc.terminate()


def display(rx, events, restart):
    import tkinter as tk
    root = tk.Tk()
    root.withdraw()
    label = tk.Label(root)
    label.pack()
    state = Display()
    last = None
    reason = None
    started = time.monotonic()

    def tick():
        nonlocal last, reason
        now = time.monotonic()
        if restart:
            # Existing signal on restart. Never re-arm from an old heartbeat.
            state.signal = True
            reason = "restart"
        else:
            if last is not None and now - last >= 2.5:
                reason = "timeout"
            try:
                while not reason and rx.poll():
                    stamp = rx.recv()
                    if time.monotonic() - stamp >= 2.5:
                        reason = "expired"
                        break
                    if last is None:
                        state.start()
                        state.signal = True
                        label.config(text="hidden")
                        events.send(("armed", time.monotonic()))
                    last = stamp
            except (EOFError, OSError):
                reason = "eof"
            if reason:
                state.cancel(reason)
            if last is None and (reason or now - started > 8):
                events.send(("no heartbeat", now))
                root.destroy()
                return
        if state.visible():
            label.config(text="visible")
            root.update_idletasks()
            if label.cget("text") == "visible":
                events.send((reason or "deadline", time.monotonic()))
            root.destroy()
            return
        root.after(25, tick)

    tick()
    root.mainloop()


def receive(pipe, seconds):
    if not pipe.poll(seconds):
        raise TimeoutError("Display did not report recovery")
    return pipe.recv()


def check(case, transport=None):
    rx, tx = mp.Pipe(False)
    events, output = mp.Pipe(False)
    controller = mp.Process(target=heartbeat, args=(tx, transport, case == "stall"))
    screen = mp.Process(target=display, args=(rx, output, False))
    try:
        screen.start()
        controller.start()
        tx.close()
        status, armed = receive(events, 10)
        if status != "armed":
            raise RuntimeError(status)
        time.sleep(.45)
        before = time.monotonic()
        if case == "kill":
            controller.kill()
        elif case == "restart":
            screen.kill()
            screen.join(2)
            screen = mp.Process(target=display, args=(rx, output, True))
            screen.start()
        elif case == "adb":
            subprocess.run(["adb", "-t", transport, "reconnect"], check=True, timeout=5)
        result, at = receive(events, 63 if case == "deadline" else 6)
        if case == "deadline":
            if result != "deadline" or not 60 <= at - armed < 61:
                raise RuntimeError((case, result, at - armed))
            print(f"deadline: restored after {at-armed:.3f}s with live heartbeat")
            return
        expected = {"kill": ("eof",), "restart": ("restart",),
                    "stall": ("timeout",), "adb": ("eof", "timeout")}
        if result not in expected[case] or not 0 <= at - before <= 4:
            raise RuntimeError((case, result, at - before))
        print(f"{case}: restored via {result}, {at-before:.3f}s after fault, {at-armed:.3f}s total")
    finally:
        for process in (screen, controller):
            if process.pid is not None:
                process.join(.4)
                if process.is_alive():
                    process.kill()
                    process.join(2)
        for pipe in (tx, rx, output, events):
            pipe.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--reconnect-ntda3", metavar="TRANSPORT_ID",
                        help="briefly interrupt the selected car's ADB transport")
    parser.add_argument("--deadline", action="store_true", help="test the full 60 s with live heartbeat")
    args = parser.parse_args()
    target = args.reconnect_ntda3
    if target:
        name = subprocess.check_output(["adb", "-t", target, "shell", "getprop ro.product.name"],
                                       timeout=5).strip()
        if name != b"NTDA3":
            raise SystemExit("Expected NTDA3")
        check("adb", target)
    else:
        for scenario in ("kill", "stall", "restart"):
            check(scenario)
        if args.deadline:
            check("deadline")
