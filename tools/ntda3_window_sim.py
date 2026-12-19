"""Desktop-only mock display. No vehicle, camera, ADB or network access."""
import math
import sys
import time


class Display:
    def __init__(self, clock=time.monotonic):
        self.clock = clock
        self.deadline = None
        self.signal = False
        self.reason = "等待开始"

    def cancel(self, reason="手动恢复"):
        self.deadline = None
        self.reason = reason

    def remaining(self):
        if self.deadline is None:
            return 0
        left = self.deadline - self.clock()
        if left <= 0:
            self.cancel("60 秒到期")
            return 0
        return left

    def start(self):
        if self.remaining() or self.signal:
            return False
        self.deadline = self.clock() + 60
        self.reason = "模拟中"
        return True

    def visible(self):
        return not self.remaining() and self.signal


def window(check=False):
    import tkinter as tk
    root = tk.Tk()
    root.title("OpenHC · 360 桌面模拟")
    if check:
        root.withdraw()
    state = Display()
    status = tk.Label(root, font=("Microsoft YaHei", 13), pady=12)
    status.pack()
    preview = tk.Label(root, width=42, height=7, fg="white", font=("Microsoft YaHei", 15))
    preview.pack(padx=14)
    bar = tk.Frame(root)
    bar.pack(pady=12)
    log = tk.Listbox(root, height=7, width=68)
    log.pack(fill="x", padx=14, pady=(0, 12))
    origin = time.monotonic()
    previous = None
    passed = False

    def render():
        nonlocal previous
        visible = state.visible()
        left = math.ceil(state.remaining())
        text = "模拟 360 画面" if visible else "模拟窗口暂不显示" if state.signal else "等待模拟信号"
        preview.config(text=text, bg="#116b53" if visible else "#192c40")
        status.config(text=f"仅电脑模拟  ·  {state.reason}  ·  剩余 {left} 秒")
        start.config(state="disabled" if left or state.signal else "normal")
        current = (state.reason, text)
        if current != previous:
            log.insert("end", f"{time.monotonic()-origin:7.2f}s   {state.reason}   {text}")
            log.see("end")
            previous = current

    def button(title, fn):
        widget = tk.Button(bar, text=title, command=lambda: (fn(), render()), padx=6)
        widget.pack(side="left", padx=3)
        return widget

    start = button("开始 60 秒", state.start)
    button("信号开", lambda: setattr(state, "signal", True))
    button("信号关", lambda: setattr(state, "signal", False))
    button("立即恢复", state.cancel)
    button("模拟失联", lambda: state.cancel("模拟失联"))
    root.bind("<Escape>", lambda _: (state.cancel(), render()))

    def tick():
        nonlocal passed
        render()
        if check and state.deadline is None:
            elapsed = time.monotonic() - origin
            passed = preview.cget("text") == "模拟 360 画面" and 60 <= elapsed < 61
            print(f"elapsed={elapsed:.3f}s restored={passed}", flush=True)
            root.destroy()
            return
        root.after(50, tick)

    if check:
        origin = time.monotonic()
        state.start()
        state.signal = True
        render()
        assert preview.cget("text") == "模拟窗口暂不显示"
        root.after(62000, root.destroy)
    tick()
    root.mainloop()
    if check and not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    window("--check" in sys.argv)
