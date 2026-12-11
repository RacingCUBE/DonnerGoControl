package app.donnergocontrol;

/*
 * Donner Go Control - Android version of Donner Go PC (C:\DonnerGoPC\donner_go_pc.py).
 * Same protocol:
 *   BLE name "DONNER GO APP", service FFF0, write FFF3 (no response), notify FFF2.
 *   Command FE 0D <group> <param> <sub> <value> 00 00 00 FF.
 *   Handshake FE 0D AB "Guitar" FF is required; the amp answers with settings dump packets BB..C0.
 * Built for Android 11: uses the old BLUETOOTH/BLUETOOTH_ADMIN + location permissions.
 */

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class MainActivity extends Activity {

    // ---------------- protocol ----------------
    static final String DEVICE_NAME = "DONNER GO APP";
    static final UUID SERVICE = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb");
    static final UUID CHAR_WRITE = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb");
    static final UUID CHAR_NOTIFY = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final byte[] HANDSHAKE = {(byte) 0xFE, 0x0D, (byte) 0xAB, 'G', 'u', 'i', 't', 'a', 'r', (byte) 0xFF};

    static byte[] packet(int g, int p, int s, int v) {
        return new byte[]{(byte) 0xFE, 0x0D, (byte) g, (byte) p, (byte) s, (byte) v, 0, 0, 0, (byte) 0xFF};
    }

    static final String[] AMP_MODELS = {"Bypass", "Clean", "Acoustic", "Overdrive", "Distortion", "Metal"};
    static final String[] AMP_KNOBS = {"Gain", "Volume", "Bass", "Treble"};
    static final int[] AMP_MAX = {30, 50, 30, 30};
    static final String[] MOD_MODES = {"Off", "Chorus", "Flanger", "Phaser", "Tremolo", "Wah"};
    static final String[][] MOD_LABELS = {
            {"-", "-", "-"},
            {"Rate", "Level", "Depth"},
            {"Rate", "Feedback", "Depth"},
            {"Rate", "Feedback", "Depth"},
            {"Rate", "Wave", "Depth"},
            {"Rate", "Depth", "Centre"}};
    static final int[][] MOD_MAX = {{30, 30, 30}, {50, 50, 50}, {50, 40, 50}, {50, 40, 50}, {50, 50, 50}, {15, 50, 50}};
    // Wah (mode 5): the app sends knob 1/2/3 as sub 0/2/3 (sub 1 is unused); other modes use 0/1/2.
    static final int[] WAH_SUB = {0, 2, 3};
    static final String[] EQ_FREQS = {"100 Hz", "200 Hz", "400 Hz", "800 Hz", "1.6 kHz", "3.2 kHz", "6.4 kHz"};
    static final int NUM_PRESETS = 11;

    // ---------------- amp state ----------------
    final HashMap<Integer, Integer> state = new HashMap<>();

    static int key(int g, int p, int s) {
        return g * 10000 + p * 100 + s;
    }

    int get(int g, int p, int s) {
        Integer v = state.get(key(g, p, s));
        return v == null ? 0 : v;
    }

    void put(int g, int p, int s, int v) {
        state.put(key(g, p, s), v);
    }

    /** Parse one 16-byte notification (same layout as the PC program). */
    boolean parse(byte[] raw) {
        if (raw.length < 16) return false;
        int[] d = new int[raw.length];
        for (int i = 0; i < raw.length; i++) d[i] = raw[i] & 0xFF;
        if (d[0] != 0xFE || d[15] != 0xFF) return false;
        int t = d[2];
        if (t == 0xBB) {
            int[][] mo = {{1, 3}, {2, 7}, {3, 11}};
            for (int[] m : mo) for (int k = 0; k < 4; k++) put(1, m[0], k, d[m[1] + k]);
        } else if (t == 0xBC) {
            int[][] mo = {{4, 3}, {5, 7}};
            for (int[] m : mo) for (int k = 0; k < 4; k++) put(1, m[0], k, d[m[1] + k]);
            for (int k = 0; k < 4; k++) put(2, 1, k, d[11 + k]);
        } else if (t == 0xBD) {
            for (int k = 0; k < 4; k++) put(2, 2, k, d[3 + k]);
            for (int k = 0; k < 3; k++) put(2, 3, k, d[7 + k]);
            for (int k = 0; k < 4; k++) put(2, 4, k, d[10 + k]);
            put(2, 5, 0, d[14]);
        } else if (t == 0xBE) {
            put(2, 5, 1, d[4]);
            put(2, 5, 2, d[5]);
            put(3, 1, 0, d[6]);   // pitch shifter volume
            put(3, 2, 0, d[7]);   // pitch
            put(3, 3, 0, d[8]);   // shifted voice volume
            put(9, 1, 0, d[9]);   // active preset
            put(4, 1, 0, d[11]);  // noise gate threshold
            put(4, 2, 0, d[12]);  // noise gate decay
            put(5, 1, 1, d[13]);  // EQ band 1
            put(5, 1, 2, d[14]);  // EQ band 2
        } else if (t == 0xBF) {
            for (int k = 0; k < 5; k++) put(5, 1, 3 + k, d[3 + k]);
            put(6, 1, 0, d[8]);
            put(6, 1, 1, d[9]);
            put(6, 1, 2, d[10]);
            put(7, 1, 0, d[11]);
            put(7, 1, 1, d[12]);
        } else if (t == 0xC0) {
            put(10, 1, 0, d[3]);  // input channel
            put(1, 6, 0, d[8]);   // amp model
            put(2, 6, 0, d[9]);   // modulation mode
            put(3, 4, 0, d[10]);  // pitch shifter on/off
            put(4, 3, 0, d[11]);  // noise gate on/off
            put(5, 2, 0, d[12]);  // EQ on/off
            put(6, 2, 0, d[13]);  // delay on/off
            put(7, 2, 0, d[14]);  // reverb on/off
        } else if (t >= 1 && t <= 10) {  // echo of a single change
            int sub = d[4];
            if (t == 2 && d[3] == 5 && (sub == 2 || sub == 3)) sub -= 1;
            put(t, d[3], sub, d[5]);
        } else {
            return false;
        }
        return true;
    }

    // ---------------- BLE ----------------
    final Handler h = new Handler(Looper.getMainLooper());
    BluetoothAdapter adapter;
    BluetoothLeScanner scanner;
    BluetoothGatt gatt;
    BluetoothGattCharacteristic writeChar;
    boolean scanning, connecting, connected, gotDump;
    final LinkedHashMap<Object, byte[]> pending = new LinkedHashMap<>();
    int oneOffCounter;
    int session;  // bumped per connection so stale handshake retries are ignored

    static final int REQ_PERM = 1, REQ_BT = 2;

    // ---------------- UI ----------------
    Button connectBtn;
    TextView status;
    final List<Runnable> refreshers = new ArrayList<>();
    boolean updating;
    final List<View> pages = new ArrayList<>();
    final List<Button> tabButtons = new ArrayList<>();
    GridLayout tabRow;
    ScrollView scroll;
    LinearLayout content;
    String[] presetNames = new String[NUM_PRESETS];
    final Button[] presetButtons = new Button[NUM_PRESETS];
    TextView activePreset;
    EditText renameEdit;

    static final int ACCENT = Color.rgb(255, 152, 0);
    static final int BTN_OFF = Color.rgb(60, 60, 60);

    int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        loadNames();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(10), dp(10), dp(10), 0);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        connectBtn = new Button(this);
        connectBtn.setText("Connect");
        connectBtn.setOnClickListener(v -> connect());
        top.addView(connectBtn);
        status = new TextView(this);
        status.setText("Not connected. Switch the amp on.");
        status.setPadding(dp(10), 0, 0, 0);
        top.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(top);

        tabRow = new GridLayout(this);  // all tabs visible, 4 per row
        tabRow.setColumnCount(4);
        root.addView(tabRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(8), 0, dp(24));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        buildPresets();
        buildAmp();
        buildMod();
        buildEq();
        buildDelayReverb();
        buildNoisePitch();
        buildInput();
        showPage(0);

        setContentView(root);
        refreshAll();

        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();
        h.postDelayed(this::connect, 300);
        h.post(pump);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        h.removeCallbacksAndMessages(null);
        stopScan();
        if (gatt != null) {
            gatt.close();
            gatt = null;
        }
    }

    void setStatus(String s) {
        status.setText(s);
    }

    void setConnected(boolean c) {
        connected = c;
        connectBtn.setEnabled(!c && !scanning && !connecting);
        connectBtn.setText(c ? "Connected" : "Connect");
    }

    void connect() {
        if (connected || scanning || connecting) return;
        if (adapter == null) {
            setStatus("This phone has no Bluetooth.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            setStatus("Allow location access: Android needs it to scan for Bluetooth devices.");
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERM);
            return;
        }
        if (!adapter.isEnabled()) {
            setStatus("Turn Bluetooth on.");
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT);
            return;
        }
        if (!locationOn()) {
            setStatus("Turn Location on: Android needs it to scan for Bluetooth devices.");
            new AlertDialog.Builder(this)
                    .setTitle("Location is off")
                    .setMessage("Android 11 only finds Bluetooth devices while Location is switched on. Open the settings?")
                    .setPositiveButton("Open settings", (d, w) -> startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        startScan();
    }

    boolean locationOn() {
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return true;
        if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
        return lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == REQ_PERM && res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) connect();
        else if (req == REQ_PERM) setStatus("Without location access the app cannot find the amp.");
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        if (req == REQ_BT && result == RESULT_OK) connect();
    }

    final ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            String name = r.getScanRecord() != null ? r.getScanRecord().getDeviceName() : null;
            if (name == null) name = r.getDevice().getName();
            if (DEVICE_NAME.equals(name)) {
                BluetoothDevice dev = r.getDevice();
                h.post(() -> onFound(dev));
            }
        }

        @Override
        public void onScanFailed(int code) {
            h.post(() -> {
                scanning = false;
                setStatus("Bluetooth scan failed (" + code + "). Try again.");
                setConnected(false);
            });
        }
    };

    final Runnable scanTimeout = () -> {
        if (scanning) {
            stopScan();
            setStatus("Amp not found. Is it switched on? Tap Connect to try again.");
            setConnected(false);
        }
    };

    void startScan() {
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            setStatus("Bluetooth is not ready. Try again.");
            return;
        }
        scanning = true;
        setConnected(false);
        setStatus("Searching for the amp...");
        ScanSettings ss = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        scanner.startScan(null, ss, scanCb);
        h.postDelayed(scanTimeout, 15000);
    }

    void stopScan() {
        if (scanning && scanner != null) {
            try {
                scanner.stopScan(scanCb);
            } catch (Exception ignored) {
            }
        }
        scanning = false;
        h.removeCallbacks(scanTimeout);
    }

    void onFound(BluetoothDevice dev) {
        if (!scanning) return;
        stopScan();
        connecting = true;
        setConnected(false);
        setStatus("Connecting...");
        gotDump = false;
        session++;
        gatt = dev.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE);
    }

    void lostConnection(String msg) {
        if (gatt != null) {
            gatt.close();
            gatt = null;
        }
        writeChar = null;
        connecting = false;
        synchronized (pending) {
            pending.clear();
        }
        setConnected(false);
        setStatus(msg);
    }

    final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int st, int newState) {
            h.post(() -> {
                if (g != gatt) return;
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    lostConnection("Disconnected from the amp. Tap Connect to reconnect.");
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int st) {
            h.post(() -> {
                if (g != gatt) return;
                BluetoothGattService svc = g.getService(SERVICE);
                if (svc == null) {
                    g.disconnect();
                    lostConnection("This is not a Donner Go amp (service missing).");
                    return;
                }
                writeChar = svc.getCharacteristic(CHAR_WRITE);
                BluetoothGattCharacteristic nc = svc.getCharacteristic(CHAR_NOTIFY);
                if (writeChar == null || nc == null) {
                    g.disconnect();
                    lostConnection("Unexpected amp firmware (characteristics missing).");
                    return;
                }
                writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                g.setCharacteristicNotification(nc, true);
                BluetoothGattDescriptor cccd = nc.getDescriptor(CCCD);
                if (cccd != null) {
                    cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    g.writeDescriptor(cccd);
                } else {
                    startHandshake(session, 0);
                }
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int st) {
            h.post(() -> {
                if (g == gatt) startHandshake(session, 0);
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v == null) return;
            byte[] data = v.clone();
            h.post(() -> onData(data));
        }
    };

    void startHandshake(int sess, int attempt) {
        if (gatt == null || gotDump || sess != session) return;
        if (attempt >= 5) {
            gatt.disconnect();
            lostConnection("The amp did not answer the handshake. Tap Connect to try again.");
            return;
        }
        writeNow(HANDSHAKE);
        h.postDelayed(() -> startHandshake(sess, attempt + 1), 3000);
    }

    void onData(byte[] data) {
        if (data.length >= 3 && (data[2] & 0xFF) == 0xC0 && !gotDump) {
            gotDump = true;
            connecting = false;
            synchronized (pending) {
                pending.clear();
            }
            parse(data);
            setConnected(true);
            setStatus("Connected to Donner Go");
            refreshAll();
            return;
        }
        if (parse(data)) refreshAll();
    }

    /** Write directly, retrying shortly if the Bluetooth stack is busy. */
    void writeNow(byte[] pkt) {
        if (gatt == null || writeChar == null) return;
        writeChar.setValue(pkt);
        if (!gatt.writeCharacteristic(writeChar)) h.postDelayed(() -> writeNow(pkt), 40);
    }

    /** Queue a packet; later packets with the same key replace earlier ones (fast slider moves). */
    void queue(Object k, byte[] pkt) {
        synchronized (pending) {
            pending.remove(k);
            pending.put(k, pkt);
        }
    }

    Object oneOff() {
        return "once" + (oneOffCounter++);
    }

    final Runnable pump = new Runnable() {
        @Override
        public void run() {
            if (connected && gatt != null && writeChar != null) {
                Map.Entry<Object, byte[]> e = null;
                synchronized (pending) {
                    Iterator<Map.Entry<Object, byte[]>> it = pending.entrySet().iterator();
                    if (it.hasNext()) e = it.next();
                }
                if (e != null) {
                    writeChar.setValue(e.getValue());
                    if (gatt.writeCharacteristic(writeChar)) {
                        synchronized (pending) {
                            if (pending.get(e.getKey()) == e.getValue()) pending.remove(e.getKey());
                        }
                    }
                }
            }
            h.postDelayed(this, 35);
        }
    };

    void send(int g, int p, int s, int v) {
        if (updating || !connected) return;
        put(g, p, s, v);
        int ws = (g == 2 && p == 5) ? WAH_SUB[s] : s;
        queue(key(g, p, s), packet(g, p, ws, v));
    }

    // ---------------- UI helpers ----------------
    interface IntSup {
        int get();
    }

    interface IntUse {
        void use(int v);
    }

    void refreshAll() {
        updating = true;
        try {
            for (Runnable r : refreshers) r.run();
        } finally {
            updating = false;
        }
    }

    LinearLayout page(String title) {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        content.addView(p);
        int idx = pages.size();
        pages.add(p);
        Button t = new Button(this);
        t.setText(title);
        t.setAllCaps(false);
        t.setTextSize(12);
        t.setPadding(dp(2), 0, dp(2), 0);
        t.setOnClickListener(v -> showPage(idx));
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f));
        lp.width = 0;
        tabRow.addView(t, lp);
        tabButtons.add(t);
        return p;
    }

    void showPage(int idx) {
        for (int i = 0; i < pages.size(); i++) {
            pages.get(i).setVisibility(i == idx ? View.VISIBLE : View.GONE);
            tabButtons.get(i).setTextColor(i == idx ? ACCENT : Color.LTGRAY);
        }
        scroll.scrollTo(0, 0);
    }

    TextView heading(LinearLayout parent, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(18);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(14), 0, dp(4));
        parent.addView(t);
        return t;
    }

    TextView note(LinearLayout parent, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setPadding(0, dp(4), 0, dp(4));
        parent.addView(t);
        return t;
    }

    /** Buttons in a grid; the selected one is highlighted. */
    void choice(LinearLayout parent, String[] names, int cols, IntSup current, IntUse onPick) {
        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(cols);
        Button[] btns = new Button[names.length];
        for (int i = 0; i < names.length; i++) {
            Button b = new Button(this);
            b.setText(names[i]);
            b.setAllCaps(false);
            final int n = i;
            b.setOnClickListener(v -> {
                if (!connected) return;
                onPick.use(n);
                refreshAll();
            });
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f));
            lp.width = 0;
            grid.addView(b, lp);
            btns[i] = b;
        }
        parent.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshers.add(() -> {
            int cur = current.get();
            for (int i = 0; i < btns.length; i++) {
                btns[i].setTextColor(i == cur ? Color.BLACK : Color.WHITE);
                btns[i].getBackground().setTint(i == cur ? ACCENT : BTN_OFF);
            }
        });
    }

    interface KeySup {
        int[] get();
    }

    interface LabelSup {
        String get();
    }

    interface MaxSup {
        int get();
    }

    /** A labelled slider bound to amp state key.get() -> {g,p,s}. */
    void slider(LinearLayout parent, LabelSup label, KeySup key, MaxSup max, IntSup enabled) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(6), 0, dp(2));
        LinearLayout line = new LinearLayout(this);
        TextView lab = new TextView(this);
        lab.setTextSize(15);
        TextView val = new TextView(this);
        val.setTextSize(15);
        val.setGravity(Gravity.END);
        line.addView(lab, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        line.addView(val);
        row.addView(line);
        SeekBar bar = new SeekBar(this);
        bar.setPadding(dp(8), dp(10), dp(8), dp(10));
        row.addView(bar);
        parent.addView(row);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                val.setText(String.valueOf(progress));
                if (fromUser) {
                    int[] k = key.get();
                    send(k[0], k[1], k[2], progress);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
            }
        });
        refreshers.add(() -> {
            lab.setText(label.get());
            bar.setMax(max.get());
            int[] k = key.get();
            bar.setProgress(get(k[0], k[1], k[2]));
            val.setText(String.valueOf(bar.getProgress()));
            boolean en = enabled == null || enabled.get() != 0;
            bar.setEnabled(en);
            row.setAlpha(en ? 1f : 0.4f);
        });
    }

    void slider(LinearLayout parent, String label, int g, int p, int s, int max) {
        slider(parent, () -> label, () -> new int[]{g, p, s}, () -> max, null);
    }

    interface BoolSup {
        boolean get();
    }

    interface BoolUse {
        void use(boolean v);
    }

    /** Checkbox with its own get/set logic. */
    void onOff(LinearLayout parent, String label, BoolSup isOn, BoolUse set) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextSize(16);
        cb.setPadding(dp(4), dp(8), 0, dp(8));
        cb.setOnClickListener(v -> {
            if (connected) set.use(cb.isChecked());
            refreshAll();
        });
        parent.addView(cb);
        refreshers.add(() -> cb.setChecked(isOn.get()));
    }

    void onOff(LinearLayout parent, String label, int g, int p, int s) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextSize(16);
        cb.setPadding(dp(4), dp(8), 0, dp(8));
        cb.setOnClickListener(v -> {
            if (!connected) {
                refreshAll();
                return;
            }
            send(g, p, s, cb.isChecked() ? 1 : 0);
        });
        parent.addView(cb);
        refreshers.add(() -> cb.setChecked(get(g, p, s) != 0));
    }

    // ---------------- pages ----------------
    void buildAmp() {
        LinearLayout f = page("Amp");
        heading(f, "Amp model");
        choice(f, AMP_MODELS, 3, () -> get(1, 6, 0), n -> send(1, 6, 0, n));
        for (int k = 0; k < 4; k++) {
            final int kk = k;
            slider(f, () -> AMP_KNOBS[kk], () -> new int[]{1, get(1, 6, 0), kk}, () -> AMP_MAX[kk], null);
        }
    }

    // The amp has ONE modulation slot (mode byte: 0 = off, 1..5 = type), so only one
    // modulation effect can run at a time. Like the Donner app, "off" remembers the
    // type and switching on again restores it.
    int lastMod = 1;

    /** Modulation type shown on the page: the active one, or the last one used while off. */
    int modType() {
        int m = Math.min(get(2, 6, 0), 5);
        if (m > 0) lastMod = m;
        return lastMod;
    }

    void buildMod() {
        LinearLayout f = page("Modulation");
        heading(f, "Modulation");
        onOff(f, "Modulation on", () -> get(2, 6, 0) != 0, on -> send(2, 6, 0, on ? modType() : 0));
        String[] types = java.util.Arrays.copyOfRange(MOD_MODES, 1, MOD_MODES.length);
        choice(f, types, 3, () -> get(2, 6, 0) - 1, n -> {
            int t = n + 1;
            send(2, 6, 0, get(2, 6, 0) == t ? 0 : t);   // tap the active effect again = off
            if (t > 0) lastMod = t;
        });
        note(f, "Only one modulation effect can run at a time (the amp has one modulation slot). "
                + "Tap the lit effect again to turn it off.");
        for (int k = 0; k < 3; k++) {
            final int kk = k;
            slider(f,
                    () -> MOD_LABELS[modType()][kk],
                    () -> new int[]{2, modType(), kk},
                    () -> MOD_MAX[modType()][kk],
                    () -> get(2, 6, 0));
        }
    }

    void buildEq() {
        LinearLayout f = page("EQ");
        heading(f, "Equalizer");
        onOff(f, "EQ on", 5, 2, 0);
        for (int b = 1; b <= 7; b++) slider(f, EQ_FREQS[b - 1], 5, 1, b, 30);
        Button flat = new Button(this);
        flat.setText("Flat (all bands to 15)");
        flat.setAllCaps(false);
        flat.setOnClickListener(v -> {
            for (int b = 1; b <= 7; b++) send(5, 1, b, 15);
            refreshAll();
        });
        f.addView(flat);
    }

    void buildDelayReverb() {
        LinearLayout f = page("Delay / Reverb");
        heading(f, "Delay");
        onOff(f, "Delay on", 6, 2, 0);
        slider(f, "Time", 6, 1, 0, 60);
        slider(f, "Feedback", 6, 1, 1, 45);
        slider(f, "Level", 6, 1, 2, 50);
        heading(f, "Reverb");
        onOff(f, "Reverb on", 7, 2, 0);
        slider(f, "Time", 7, 1, 0, 45);
        slider(f, "Level", 7, 1, 1, 50);
    }

    void buildNoisePitch() {
        LinearLayout f = page("Gate / Pitch");
        heading(f, "Noise gate");
        onOff(f, "Noise gate on", 4, 3, 0);
        slider(f, "Threshold", 4, 1, 0, 40);
        slider(f, "Decay", 4, 2, 0, 38);
        heading(f, "Pitch shifter");
        onOff(f, "Pitch shifter on", 3, 4, 0);
        slider(f, "Volume", 3, 1, 0, 50);
        slider(f, "Pitch", 3, 2, 0, 24);
        slider(f, "Shift volume", 3, 3, 0, 50);
    }

    void buildInput() {
        LinearLayout f = page("Input");
        heading(f, "AUX input channel");
        choice(f, new String[]{"Line in", "Bluetooth", "OTG (USB)"}, 1, () -> get(10, 1, 0), n -> send(10, 1, 0, n));
    }

    void buildPresets() {
        LinearLayout f = page("Presets");
        activePreset = heading(f, "Active preset: -");
        note(f, "Tap a preset to switch the amp to it.");
        for (int i = 0; i < NUM_PRESETS; i++) {
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            final int n = i;
            b.setOnClickListener(v -> loadPreset(n));
            f.addView(b);
            presetButtons[i] = b;
        }

        Button save = new Button(this);
        save.setText("Save current sound to active preset");
        save.setAllCaps(false);
        save.setOnClickListener(v -> savePreset());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        f.addView(save, lp);

        LinearLayout ren = new LinearLayout(this);
        ren.setGravity(Gravity.CENTER_VERTICAL);
        renameEdit = new EditText(this);
        renameEdit.setSingleLine(true);
        renameEdit.setHint("Name (max 8)");
        renameEdit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8)});
        ren.addView(renameEdit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button rb = new Button(this);
        rb.setText("Rename");
        rb.setAllCaps(false);
        rb.setOnClickListener(v -> renamePreset());
        ren.addView(rb);
        f.addView(ren);

        Button reset = new Button(this);
        reset.setText("Reset active preset...");
        reset.setAllCaps(false);
        reset.setOnClickListener(v -> resetPreset());
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = dp(20);
        f.addView(reset, lp2);

        refreshers.add(this::showPresets);
    }

    String presetLabel(int n) {
        String name = presetNames[n].trim();
        return name.isEmpty() ? "Preset " + (n + 1) : name;
    }

    void showPresets() {
        int act = get(9, 1, 0);
        for (int i = 0; i < NUM_PRESETS; i++) {
            Button b = presetButtons[i];
            b.setText(String.format("%2d    %s", i + 1, presetLabel(i)));
            boolean on = connected && i == act;
            b.setTextColor(on ? Color.BLACK : Color.WHITE);
            b.getBackground().setTint(on ? ACCENT : BTN_OFF);
        }
        if (connected && act >= 0 && act < NUM_PRESETS) {
            activePreset.setText("Active preset: " + (act + 1) + "  (" + presetLabel(act) + ")");
            if (!renameEdit.hasFocus()) renameEdit.setText(presetNames[act].trim());
        } else {
            activePreset.setText("Active preset: -");
        }
    }

    void loadPreset(int n) {
        if (!connected || n == get(9, 1, 0)) return;
        queue(key(9, 1, 0), packet(9, 1, 0, n));
        put(9, 1, 0, n);
        setStatus("Loading preset " + (n + 1) + "...");
        // Like the app: ask the amp for all settings again once it has switched.
        h.postDelayed(() -> queue("handshake", HANDSHAKE), 1500);
        refreshAll();
    }

    void savePreset() {
        if (!connected) return;
        int n = get(9, 1, 0);
        new AlertDialog.Builder(this)
                .setTitle("Save preset")
                .setMessage("Overwrite preset " + (n + 1) + " with the current sound?")
                .setPositiveButton("Save", (d, w) -> {
                    queue(oneOff(), new byte[]{(byte) 0xFE, 0x0D, 0x09, 0x01, 0x01, 0, 0, 0, 0, (byte) 0xFF});
                    setStatus("Saved to preset " + (n + 1) + ".");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    void renamePreset() {
        if (!connected) return;
        int n = get(9, 1, 0);
        StringBuilder sb = new StringBuilder();
        for (char c : renameEdit.getText().toString().toCharArray()) sb.append(c >= 32 && c < 127 ? c : '?');
        String name = sb.length() > 8 ? sb.substring(0, 8) : sb.toString();
        presetNames[n] = name;
        saveNames();
        byte[] pkt = new byte[16];
        pkt[0] = (byte) 0xFE;
        pkt[1] = 0x0D;
        pkt[2] = 0x09;
        pkt[3] = 0x02;
        pkt[4] = (byte) n;
        String padded = String.format("%-8s", name);
        for (int i = 0; i < 8; i++) pkt[5 + i] = (byte) padded.charAt(i);
        pkt[13] = 0;
        pkt[14] = 0;
        pkt[15] = (byte) 0xFF;
        queue(oneOff(), pkt);
        renameEdit.clearFocus();
        refreshAll();
        setStatus("Preset " + (n + 1) + " renamed to '" + name.trim() + "'.");
    }

    void resetPreset() {
        if (!connected) return;
        int n = get(9, 1, 0);
        new AlertDialog.Builder(this)
                .setTitle("Reset preset")
                .setMessage("Reset preset " + (n + 1) + " on the amp? Its saved sound will be lost.")
                .setPositiveButton("Reset", (d, w) -> {
                    queue(oneOff(), new byte[]{(byte) 0xFE, 0x0D, 0x09, 0x01, 0x02, 0, 0, 0, 0, (byte) 0xFF});
                    h.postDelayed(() -> queue("handshake", HANDSHAKE), 1500);
                    setStatus("Preset " + (n + 1) + " reset.");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    void loadNames() {
        SharedPreferences sp = getSharedPreferences("presets", MODE_PRIVATE);
        for (int i = 0; i < NUM_PRESETS; i++) presetNames[i] = sp.getString("name" + i, "");
    }

    void saveNames() {
        SharedPreferences.Editor e = getSharedPreferences("presets", MODE_PRIVATE).edit();
        for (int i = 0; i < NUM_PRESETS; i++) e.putString("name" + i, presetNames[i]);
        e.apply();
    }
}
