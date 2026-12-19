"""NTDA3 ViewMonitor read-only 60 s entry trace. No log clearing or system changes."""
import datetime, pathlib, subprocess, sys, time
adb = [sys.argv[1], "-t", sys.argv[2]]
out = pathlib.Path(sys.argv[3])
out.mkdir(parents=True, exist_ok=True)
if b"NTDA3" not in subprocess.check_output(adb + ["shell", "getprop ro.product.name"]):
    raise SystemExit("Expected NTDA3")
filters = ["-v","threadtime","ReverseService:I","WindowActivity:I","wanghuanreverse:I","*:S"]
def dump():
    return subprocess.check_output(adb + ["logcat","-d"] + filters, timeout=8).splitlines()
old = set(dump())
path = out / (datetime.datetime.now().strftime("%Y%m%d-%H%M%S") + ".log")
with path.open("xb") as f:
    proc = subprocess.Popen(adb + ["logcat"] + filters, stdout=f)
    try:
        print("READY 60s", path, flush=True)
        time.sleep(60)
    finally:
        proc.terminate()
        proc.wait(timeout=5)
lines = [s for s in path.read_bytes().splitlines() if s and s not in old and not s.startswith(b"---")]
path.write_bytes(b"\n".join(lines)+b"\n")
print("DONE", len(lines), flush=True)
