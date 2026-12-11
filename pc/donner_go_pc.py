"""Donner Go PC - control a Donner Go guitar amp from Windows over Bluetooth LE.

Protocol (taken from the Donner Go Android app, v1.21):
  - BLE device name "DONNER GO APP", service FFF0, write to FFF3, notifications on FFF2.
  - Command:  FE 0D <group> <param> <sub> <value> 00 00 00 FF
  - Handshake on connect: FE 0D AB "Guitar" FF  -> amp answers with a full
    settings dump (packets BB..C0, 16 bytes each).
  - Single changes are echoed back as FE 0F <group> <param> <sub> <value> ... FF.
"""
import asyncio
import json
import os
import queue
import threading
import time
import tkinter as tk
from tkinter import messagebox, ttk

from bleak import BleakClient, BleakScanner

DEVICE_NAME = "DONNER GO APP"
CHAR_WRITE = "0000fff3-0000-1000-8000-00805f9b34fb"
CHAR_NOTIFY = "0000fff2-0000-1000-8000-00805f9b34fb"
HANDSHAKE = bytes.fromhex("FE0DAB477569746172FF")  # "Guitar"


def packet(g, p, s, v):
    return bytes([0xFE, 0x0D, g, p, s, v & 0xFF, 0, 0, 0, 0xFF])


AMP_MODELS = ["Bypass", "Clean", "Acoustic", "Overdrive", "Distortion", "Metal"]
MOD_MODES = ["Off", "Chorus", "Flanger", "Phaser", "Tremolo", "Wah"]
# Knob labels and ranges per modulation mode (from the app's UI code).
MOD_KNOBS = {
    0: [("-", 30), ("-", 30), ("-", 30)],
    1: [("Rate", 50), ("Level", 50), ("Depth", 50)],
    2: [("Rate", 50), ("Feedback", 40), ("Depth", 50)],
    3: [("Rate", 50), ("Feedback", 40), ("Depth", 50)],
    4: [("Rate", 50), ("Wave", 50), ("Depth", 50)],
    5: [("Rate", 15), ("Depth", 50), ("Centre", 50)],
}
# Wah (mod mode 5): the app sends knob 1/2/3 as sub 0/2/3 (sub 1 is unused); other modes use 0/1/2.
WAH_SUB = (0, 2, 3)
AMP_KNOBS = [("Gain", 30), ("Volume", 50), ("Bass", 30), ("Treble", 30)]
NUM_PRESETS = 11  # the amp has 11 user presets (0..10); the app code has a 12th slot unused on this model
LOG_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "amp_log.txt")


def log(direction, data):
    """Append one packet to amp_log.txt (diagnostics)."""
    try:
        with open(LOG_FILE, "a", encoding="utf-8") as f:
            f.write("%s %s %s\n" % (time.strftime("%H:%M:%S"), direction, bytes(data).hex(" ").upper()))
    except OSError:
        pass


try:  # start a fresh log when it grows past 1 MB
    if os.path.getsize(LOG_FILE) > 1_000_000:
        os.remove(LOG_FILE)
except OSError:
    pass

NAMES_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "preset_names.json")


class Amp:
    """Holds the amp state. key = (group, param, sub) -> value."""

    def __init__(self):
        self.v = {}

    def get(self, key, default=0):
        return self.v.get(key, default)

    def parse(self, d):
        """Parse one 16-byte notification. Returns True if state changed."""
        if len(d) < 16 or d[0] != 0xFE or d[15] != 0xFF:
            return False
        t = d[2]
        v = self.v
        if t == 0xBB:  # amp models 1..3: gain, level, bass, high
            for m, off in ((1, 3), (2, 7), (3, 11)):
                for k in range(4):
                    v[(1, m, k)] = d[off + k]
        elif t == 0xBC:  # amp models 4, 5 + modulation 1
            for m, off in ((4, 3), (5, 7)):
                for k in range(4):
                    v[(1, m, k)] = d[off + k]
            for k in range(4):
                v[(2, 1, k)] = d[11 + k]
        elif t == 0xBD:  # modulation 2..5
            for k in range(4):
                v[(2, 2, k)] = d[3 + k]
            for k in range(3):
                v[(2, 3, k)] = d[7 + k]
            for k in range(4):
                v[(2, 4, k)] = d[10 + k]
            v[(2, 5, 0)] = d[14]
        elif t == 0xBE:
            v[(2, 5, 1)] = d[4]
            v[(2, 5, 2)] = d[5]
            v[(3, 1, 0)] = d[6]   # pitch shifter volume
            v[(3, 2, 0)] = d[7]   # pitch
            v[(3, 3, 0)] = d[8]   # shifted voice volume
            v[(9, 1, 0)] = d[9]   # active user preset (0..11)
            v[(4, 1, 0)] = d[11]  # noise gate threshold
            v[(4, 2, 0)] = d[12]  # noise gate decay
            v[(5, 1, 1)] = d[13]  # EQ band 1
            v[(5, 1, 2)] = d[14]  # EQ band 2
        elif t == 0xBF:
            for k in range(5):
                v[(5, 1, 3 + k)] = d[3 + k]  # EQ bands 3..7
            v[(6, 1, 0)] = d[8]   # delay time
            v[(6, 1, 1)] = d[9]   # delay feedback
            v[(6, 1, 2)] = d[10]  # delay level
            v[(7, 1, 0)] = d[11]  # reverb time
            v[(7, 1, 1)] = d[12]  # reverb level
        elif t == 0xC0:
            v[(10, 1, 0)] = d[3]  # input channel
            v[(1, 6, 0)] = d[8]   # amp model
            v[(2, 6, 0)] = d[9]   # modulation mode
            v[(3, 4, 0)] = d[10]  # pitch shifter on/off
            v[(4, 3, 0)] = d[11]  # noise gate on/off
            v[(5, 2, 0)] = d[12]  # EQ on/off
            v[(6, 2, 0)] = d[13]  # delay on/off
            v[(7, 2, 0)] = d[14]  # reverb on/off
        elif 1 <= t <= 10:  # echo of a single change
            sub = d[4]
            if t == 2 and d[3] == 5 and sub in (2, 3):
                sub -= 1  # Wah: amp subs 2,3 are our knobs 1,2 (see WAH_SUB)
            v[(t, d[3], sub)] = d[5]
        else:
            return False
        return True


class BleWorker(threading.Thread):
    """Runs the BLE connection in its own asyncio loop."""

    def __init__(self, to_gui):
        super().__init__(daemon=True)
        self.to_gui = to_gui
        self.loop = asyncio.new_event_loop()
        self.pending = {}  # key -> packet, coalesces fast slider moves
        self.lock = threading.Lock()
        self.client = None
        self.want_connect = threading.Event()

    def run(self):
        asyncio.set_event_loop(self.loop)
        self.loop.run_until_complete(self.main())

    def send(self, key, pkt):
        with self.lock:
            self.pending[key] = pkt

    def status(self, text):
        self.to_gui.put(("status", text))

    async def main(self):
        while True:
            while not self.want_connect.is_set():
                await asyncio.sleep(0.2)
            self.want_connect.clear()
            try:
                await self.session()
            except Exception as e:  # noqa: BLE001
                self.status(f"Connection failed: {e}")
            self.client = None
            self.to_gui.put(("connected", False))

    async def session(self):
        self.status("Searching for the amp... (is it switched on?)")
        dev = await BleakScanner.find_device_by_name(DEVICE_NAME, timeout=12)
        if dev is None:
            self.status("Amp not found. Switch it on and click Connect.")
            return
        self.status("Connecting...")
        disconnected = asyncio.Event()
        async with BleakClient(dev, timeout=20,
                               disconnected_callback=lambda _: disconnected.set()) as c:
            self.client = c
            got_dump = asyncio.Event()

            def on_notify(_, data):
                if len(data) >= 3 and data[2] == 0xC0:
                    got_dump.set()
                log("IN ", data)
                self.to_gui.put(("data", bytes(data)))

            await c.start_notify(CHAR_NOTIFY, on_notify)
            for _ in range(5):
                await c.write_gatt_char(CHAR_WRITE, HANDSHAKE, response=False)
                try:
                    await asyncio.wait_for(got_dump.wait(), 3)
                    break
                except asyncio.TimeoutError:
                    continue
            if not got_dump.is_set():
                self.status("The amp did not answer the handshake.")
                return
            with self.lock:
                self.pending.clear()
            self.to_gui.put(("connected", True))
            self.status("Connected to Donner Go")
            while not disconnected.is_set():
                with self.lock:
                    items = list(self.pending.items())
                    self.pending.clear()
                for _, pkt in items:
                    log("OUT", pkt)
                    await c.write_gatt_char(CHAR_WRITE, pkt, response=False)
                    await asyncio.sleep(0.03)
                await asyncio.sleep(0.06)
            self.status("Disconnected from the amp.")


class App:
    def __init__(self, root):
        self.root = root
        self.amp = Amp()
        self.q = queue.Queue()
        self.ble = BleWorker(self.q)
        self.ble.start()
        self.updating = False  # True while we set widgets from amp data
        self.connected = False
        self.widgets = []      # (refresh_fn) called after every state update

        root.title("Donner Go PC")
        root.geometry("720x480")
        root.minsize(640, 420)
        style = ttk.Style()
        try:
            style.theme_use("clam")
        except tk.TclError:
            pass

        top = ttk.Frame(root, padding=(10, 8))
        top.pack(fill="x")
        self.connect_btn = ttk.Button(top, text="Connect", command=self.connect)
        self.connect_btn.pack(side="left")
        self.status_var = tk.StringVar(value="Not connected. Switch the amp on and click Connect.")
        ttk.Label(top, textvariable=self.status_var).pack(side="left", padx=12)

        nb = ttk.Notebook(root)
        nb.pack(fill="both", expand=True, padx=10, pady=(0, 10))
        self.build_presets(nb)
        self.build_amp(nb)
        self.build_mod(nb)
        self.build_eq(nb)
        self.build_delay_reverb(nb)
        self.build_noise_pitch(nb)
        self.build_input(nb)

        root.after(50, self.poll)
        root.after(300, self.connect)

    # ---------- helpers ----------
    def send(self, g, p, s, v):
        if self.updating or not self.connected:
            return
        self.amp.v[(g, p, s)] = int(v)
        ws = WAH_SUB[s] if (g, p) == (2, 5) else s
        self.ble.send((g, p, s), packet(g, p, ws, int(v)))

    def slider(self, parent, label, key_fn, maxv, row, col=0, vertical=False, offset=0):
        """A slider bound to amp state key_fn() -> (g,p,s).
        offset: shown value = raw value + offset (e.g. drum tempo raw 0..200 = 40..240 BPM)."""
        frm = ttk.Frame(parent)
        frm.grid(row=row, column=col, sticky="nsew", padx=8, pady=4)
        lab = ttk.Label(frm, text=label, width=12 if not vertical else None)
        var = tk.IntVar()
        if vertical:
            sc = tk.Scale(frm, from_=maxv, to=0, orient="vertical", variable=var,
                          length=200, showvalue=True)
            sc.pack(side="top")
            lab.pack(side="top")
        else:
            lab.pack(side="left")
            sc = tk.Scale(frm, from_=offset, to=maxv + offset, orient="horizontal", variable=var,
                          length=380, showvalue=True)
            sc.pack(side="left", fill="x", expand=True)

        def on_change(_val):
            key = key_fn()
            raw = var.get() - offset
            # Tk may fire this later for values we set ourselves; skip those.
            if raw == self.amp.get(key, None):
                return
            self.send(*key, raw)

        sc.configure(command=on_change)

        def refresh():
            var.set(self.amp.get(key_fn()) + offset)
        self.widgets.append(refresh)
        return lab, sc, var

    def switch(self, parent, label, key, row, col=0):
        var = tk.IntVar()

        def on_toggle():
            self.send(*key, var.get())
        cb = ttk.Checkbutton(parent, text=label, variable=var, command=on_toggle)
        cb.grid(row=row, column=col, sticky="w", padx=8, pady=6)
        self.widgets.append(lambda: var.set(1 if self.amp.get(key) else 0))
        return var

    # ---------- tabs ----------
    def build_amp(self, nb):
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="Amp")
        self.amp_model = tk.IntVar()
        models = ttk.Frame(f)
        models.grid(row=0, column=0, sticky="w", pady=(0, 10))
        for i, name in enumerate(AMP_MODELS):
            ttk.Radiobutton(models, text=name, value=i, variable=self.amp_model,
                            command=self.on_amp_model).pack(side="left", padx=6)
        for k, (name, mx) in enumerate(AMP_KNOBS):
            self.slider(f, name, lambda k=k: (1, self.amp_model.get(), k), mx, row=1 + k)
        self.widgets.insert(0, lambda: self.amp_model.set(self.amp.get((1, 6, 0))))

    def on_amp_model(self):
        self.send(1, 6, 0, self.amp_model.get())
        self.refresh_all()

    # The amp has ONE modulation slot (mode byte: 0 = off, 1..5 = type), so only one
    # modulation effect can run at a time. Like the Donner app, "off" remembers the
    # type and switching on again restores it.
    def build_mod(self, nb):
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="Modulation")
        self.mod_on = tk.BooleanVar()
        self.mod_type = tk.IntVar(value=1)   # shown type: active one, or last used while off
        ttk.Checkbutton(f, text="Modulation on", variable=self.mod_on,
                        command=self.on_mod_switch).grid(row=0, column=0, sticky="w", padx=8)
        modes = ttk.Frame(f)
        modes.grid(row=1, column=0, sticky="w", pady=(4, 2))
        for i, name in enumerate(MOD_MODES[1:], start=1):
            ttk.Radiobutton(modes, text=name, value=i, variable=self.mod_type,
                            command=self.on_mod_type).pack(side="left", padx=6)
        ttk.Label(f, text="Only one modulation effect can run at a time (the amp has one modulation slot). "
                          "Click the selected effect again to turn it off.",
                  foreground="gray").grid(row=2, column=0, sticky="w", padx=8, pady=(0, 8))
        self.mod_widgets = []
        for k in range(3):
            lab, sc, _ = self.slider(f, "", lambda k=k: (2, self.mod_type.get(), k), 50, row=3 + k)
            self.mod_widgets.append((lab, sc))
        self.widgets.insert(0, self.sync_mod)
        self.widgets.append(self.relabel_mod)

    def sync_mod(self):
        m = min(self.amp.get((2, 6, 0), 0), 5)
        self.mod_on.set(m != 0)
        if m:
            self.mod_type.set(m)

    def relabel_mod(self):
        knobs = MOD_KNOBS.get(self.mod_type.get(), MOD_KNOBS[1])
        for (lab, sc), (name, mx) in zip(self.mod_widgets, knobs):
            lab.configure(text=name)
            sc.configure(to=mx, state="normal" if self.mod_on.get() else "disabled")

    def on_mod_switch(self):
        self.send(2, 6, 0, self.mod_type.get() if self.mod_on.get() else 0)
        self.refresh_all()

    def on_mod_type(self):
        t = self.mod_type.get()
        # clicking the effect that is already running turns modulation off
        self.send(2, 6, 0, 0 if self.amp.get((2, 6, 0), 0) == t else t)
        self.refresh_all()

    def build_eq(self, nb):
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="EQ")
        self.switch(f, "EQ on", (5, 2, 0), row=0)
        bands = ttk.Frame(f)
        bands.grid(row=1, column=0, sticky="w")
        self.eq_vars = []
        # Band centre frequencies, as printed on the Donner Go app's EQ panel (aux_eq_1.png)
        freqs = ["100 Hz", "200 Hz", "400 Hz", "800 Hz", "1.6 kHz", "3.2 kHz", "6.4 kHz"]
        for b in range(1, 8):
            _, _, var = self.slider(bands, freqs[b - 1], lambda b=b: (5, 1, b), 30,
                                    row=0, col=b - 1, vertical=True)
            self.eq_vars.append((b, var))
        ttk.Button(f, text="Flat (all bands to 15)", command=self.eq_flat).grid(
            row=2, column=0, sticky="w", padx=8, pady=8)

    def eq_flat(self):
        for b, var in self.eq_vars:
            var.set(15)
            self.send(5, 1, b, 15)

    def build_delay_reverb(self, nb):
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="Delay / Reverb")
        self.switch(f, "Delay on", (6, 2, 0), row=0)
        self.slider(f, "Time", lambda: (6, 1, 0), 60, row=1)
        self.slider(f, "Feedback", lambda: (6, 1, 1), 45, row=2)
        self.slider(f, "Level", lambda: (6, 1, 2), 50, row=3)
        ttk.Separator(f).grid(row=4, column=0, sticky="ew", pady=8)
        self.switch(f, "Reverb on", (7, 2, 0), row=5)
        self.slider(f, "Time", lambda: (7, 1, 0), 45, row=6)
        self.slider(f, "Level", lambda: (7, 1, 1), 50, row=7)

    def build_noise_pitch(self, nb):
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="Noise gate / Pitch")
        self.switch(f, "Noise gate on", (4, 3, 0), row=0)
        self.slider(f, "Threshold", lambda: (4, 1, 0), 40, row=1)
        self.slider(f, "Decay", lambda: (4, 2, 0), 38, row=2)
        ttk.Separator(f).grid(row=3, column=0, sticky="ew", pady=8)
        self.switch(f, "Pitch shifter on", (3, 4, 0), row=4)
        self.slider(f, "Volume", lambda: (3, 1, 0), 50, row=5)
        self.slider(f, "Pitch", lambda: (3, 2, 0), 24, row=6)
        self.slider(f, "Shift volume", lambda: (3, 3, 0), 50, row=7)

    def build_input(self, nb):
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="Input")
        self.input_ch = tk.IntVar()
        ttk.Label(f, text="AUX input channel:").grid(row=0, column=0, sticky="w", padx=8, pady=6)
        for i, name in enumerate(("Line in", "Bluetooth", "OTG (USB)")):
            ttk.Radiobutton(f, text=name, value=i, variable=self.input_ch,
                            command=lambda: self.send(10, 1, 0, self.input_ch.get())).grid(
                row=1 + i, column=0, sticky="w", padx=24)
        self.widgets.append(lambda: self.input_ch.set(self.amp.get((10, 1, 0))))

    def build_presets(self, nb):
        f = ttk.Frame(nb, padding=10)
        nb.add(f, text="Presets")
        self.preset_names = self.load_names()
        ttk.Label(f, text="Click a preset to switch the amp to it.").grid(
            row=0, column=0, columnspan=2, sticky="w", pady=(0, 6))
        self.preset_list = tk.Listbox(f, height=NUM_PRESETS, width=28, exportselection=False,
                                      font=("Segoe UI", 11), activestyle="none")
        self.preset_list.grid(row=1, column=0, rowspan=6, sticky="nsw")
        self.preset_list.bind("<<ListboxSelect>>", self.on_preset_click)
        self.fill_preset_list()

        side = ttk.Frame(f, padding=(16, 0))
        side.grid(row=1, column=1, sticky="nw")
        self.active_var = tk.StringVar(value="Active preset: -")
        ttk.Label(side, textvariable=self.active_var, font=("Segoe UI", 11, "bold")).pack(anchor="w")
        ttk.Button(side, text="Save current sound to active preset",
                   command=self.preset_save).pack(anchor="w", pady=(12, 4), fill="x")
        ren = ttk.Frame(side)
        ren.pack(anchor="w", pady=4, fill="x")
        self.rename_var = tk.StringVar()
        ttk.Entry(ren, textvariable=self.rename_var, width=12).pack(side="left")
        ttk.Button(ren, text="Rename active preset", command=self.preset_rename).pack(side="left", padx=6)
        ttk.Label(side, text="(names: max 8 characters)", foreground="#666").pack(anchor="w")
        ttk.Button(side, text="Reset active preset...", command=self.preset_reset).pack(
            anchor="w", pady=(16, 4), fill="x")
        self.widgets.append(self.show_active_preset)

    def load_names(self):
        try:
            with open(NAMES_FILE, encoding="utf-8") as fh:
                names = json.load(fh)
            return [str(n)[:8] for n in names][:NUM_PRESETS] + [""] * (NUM_PRESETS - len(names))
        except (OSError, ValueError):
            return [""] * NUM_PRESETS

    def save_names(self):
        with open(NAMES_FILE, "w", encoding="utf-8") as fh:
            json.dump(self.preset_names, fh)

    def fill_preset_list(self):
        self.preset_list.delete(0, "end")
        for i in range(NUM_PRESETS):
            name = self.preset_names[i].strip()
            self.preset_list.insert("end", f"  {i + 1:>2}   {name}" if name else f"  {i + 1:>2}   Preset {i + 1}")

    def show_active_preset(self):
        n = self.amp.get((9, 1, 0))
        if 0 <= n < NUM_PRESETS:
            name = self.preset_names[n].strip() or f"Preset {n + 1}"
            self.active_var.set(f"Active preset: {n + 1}  ({name})")
            self.preset_list.selection_clear(0, "end")
            self.preset_list.selection_set(n)
            self.rename_var.set(self.preset_names[n].strip())

    def on_preset_click(self, _event):
        if self.updating or not self.connected:
            return
        sel = self.preset_list.curselection()
        if not sel or sel[0] == self.amp.get((9, 1, 0)):
            return
        n = sel[0]
        self.ble.send((9, 1, 0), packet(9, 1, 0, n))
        self.amp.v[(9, 1, 0)] = n
        self.status_var.set(f"Loading preset {n + 1}...")
        # Like the app: ask the amp for all settings again once it has switched.
        self.root.after(1500, lambda: self.ble.send(("handshake",), HANDSHAKE))
        self.refresh_all()

    def preset_save(self):
        if not self.connected:
            return
        n = self.amp.get((9, 1, 0))
        if messagebox.askyesno("Save preset", f"Overwrite preset {n + 1} with the current sound?"):
            self.ble.send(("save", time.time()), bytes.fromhex("FE0D09010100000000FF"))
            self.status_var.set(f"Saved to preset {n + 1}.")

    def preset_rename(self):
        if not self.connected:
            return
        n = self.amp.get((9, 1, 0))
        name = self.rename_var.get().encode("ascii", "replace")[:8].decode("ascii")
        self.preset_names[n] = name
        self.save_names()
        raw = name.ljust(8).encode("ascii")
        self.ble.send(("name", n), bytes([0xFE, 0x0D, 0x09, 0x02, n]) + raw + bytes([0, 0, 0xFF]))
        self.fill_preset_list()
        self.refresh_all()
        self.status_var.set(f"Preset {n + 1} renamed to '{name.strip()}'.")

    def preset_reset(self):
        if not self.connected:
            return
        n = self.amp.get((9, 1, 0))
        if messagebox.askyesno("Reset preset",
                               f"Reset preset {n + 1} on the amp? Its saved sound will be lost.",
                               icon="warning"):
            self.ble.send(("reset", time.time()), bytes.fromhex("FE0D09010200000000FF"))
            self.root.after(1500, lambda: self.ble.send(("handshake",), HANDSHAKE))
            self.status_var.set(f"Preset {n + 1} reset.")

    # ---------- plumbing ----------
    def connect(self):
        if not self.connected:
            self.connect_btn.configure(state="disabled")
            self.ble.want_connect.set()

    def refresh_all(self):
        self.updating = True
        try:
            for fn in self.widgets:
                fn()
        finally:
            self.updating = False

    def poll(self):
        changed = False
        try:
            while True:
                kind, payload = self.q.get_nowait()
                if kind == "data":
                    changed |= self.amp.parse(payload)
                elif kind == "status":
                    self.status_var.set(payload)
                elif kind == "connected":
                    self.connected = payload
                    self.connect_btn.configure(
                        state="disabled" if payload else "normal",
                        text="Connected" if payload else "Connect")
        except queue.Empty:
            pass
        if changed:
            self.refresh_all()
        self.root.after(50, self.poll)


def main():
    root = tk.Tk()
    App(root)
    root.mainloop()


if __name__ == "__main__":
    main()
