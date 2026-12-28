package com.fifi.fighters;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.content.pm.PackageManager;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Vibrator;
import android.provider.Settings;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Fifi Fighters para Android: o jogo (assets/www) roda num WebView em tela cheia.
 * O Android lê os controles de videogame Bluetooth e os celulares que entram como controle
 * por Bluetooth, e passa os botões para o jogo (js/app.js: FifiExt.input / FifiExt.slot).
 * Botões em bits, na ordem do jogo: cima, baixo, esq, dir, soco, chute, poder, super, start.
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String START = "https://" + HOST + "/app.html";
    static final UUID SERVICE = UUID.fromString("6f1f1f20-46a1-4c1b-9b65-1d5e3a1f1f20");
    static final int UP = 1, DOWN = 2, LEFT = 4, RIGHT = 8, PUNCH = 16, KICK = 32, POWER = 64, SUPER = 128, START_BTN = 256;
    static final int REQ_BT = 7;

    WebView web;
    final Handler ui = new Handler(Looper.getMainLooper());
    final Slots slots = new Slots();
    final Map<Integer, Pad> pads = new HashMap<>();
    boolean wantHost = false;
    Thread hostThread;
    BluetoothServerSocket hostSocket;
    BluetoothSocket clientSocket;
    OutputStream clientOut;
    int btCount = 0;

    // ---------- tela ----------
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        web = new WebView(this);
        web.setBackgroundColor(0xff07040c);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setTextZoom(100);
        web.addJavascriptInterface(new Bridge(), "FifiNative");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (!HOST.equals(u.getHost())) return null; // internet (sala dos celulares) segue normal
                return asset(u.getPath(), req.getRequestHeaders());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { /* sem navegador */ }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                slots.resend(); // o jogo acabou de abrir: conta quem já está conectado
            }
        });
        setContentView(web);
        web.requestFocus();
        ((InputManager) getSystemService(Context.INPUT_SERVICE)).registerInputDeviceListener(devices, ui);
        ui.postDelayed(watchdog, 500);
        web.loadUrl(START);
    }

    @Override
    protected void onResume() {
        super.onResume();
        immersive();
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) immersive();
    }

    @SuppressWarnings("deprecation")
    void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @Override
    protected void onDestroy() {
        stopHost();
        closeClient(false);
        super.onDestroy();
    }

    /** Arquivos do jogo, de assets/www, servidos num endereço https (o jogo precisa de https para a sala dos celulares). */
    WebResourceResponse asset(String path, Map<String, String> reqHeaders) {
        if (path == null || path.equals("/") || path.isEmpty()) path = "/app.html";
        String mime = mime(path);
        // músicas: o player de áudio pede pedaços do arquivo (Range); os MP3 vão sem compressão no APK, então dá para pular direto
        if (mime.startsWith("audio/")) {
            try {
                AssetFileDescriptor fd = getAssets().openFd("www" + path);
                long total = fd.getLength(), start = 0, end = total - 1;
                String range = null;
                for (Map.Entry<String, String> h : reqHeaders.entrySet()) if ("range".equalsIgnoreCase(h.getKey())) range = h.getValue();
                if (range != null && range.startsWith("bytes=")) {
                    String[] r = range.substring(6).split("-", -1);
                    try {
                        if (!r[0].isEmpty()) start = Long.parseLong(r[0].trim());
                        if (r.length > 1 && !r[1].trim().isEmpty()) end = Math.min(total - 1, Long.parseLong(r[1].trim()));
                    } catch (NumberFormatException ignored) { start = 0; end = total - 1; }
                }
                InputStream in = fd.createInputStream();
                long skipped = 0;
                while (skipped < start) { long k = in.skip(start - skipped); if (k <= 0) break; skipped += k; }
                Map<String, String> h = new HashMap<>();
                h.put("Accept-Ranges", "bytes");
                h.put("Content-Length", String.valueOf(end - start + 1));
                if (range != null) h.put("Content-Range", "bytes " + start + "-" + end + "/" + total);
                return new WebResourceResponse(mime, null, range != null ? 206 : 200, range != null ? "Partial Content" : "OK", h, in);
            } catch (IOException e) { /* comprimido? cai no caminho normal */ }
        }
        try {
            InputStream in = getAssets().open("www" + path);
            boolean text = mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json");
            WebResourceResponse r = new WebResourceResponse(mime, text ? "utf-8" : null, in);
            Map<String, String> h = new HashMap<>();
            h.put("Cache-Control", "no-cache");
            r.setResponseHeaders(h);
            return r;
        } catch (IOException e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null);
        }
    }

    static String mime(String p) {
        String e = p.substring(p.lastIndexOf('.') + 1).toLowerCase();
        switch (e) {
            case "html": return "text/html";
            case "js": return "application/javascript";
            case "css": return "text/css";
            case "json": case "webmanifest": return "application/json";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "mp3": return "audio/mpeg";
            case "svg": return "image/svg+xml";
            default: return "application/octet-stream";
        }
    }

    // ---------- botão voltar ----------
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        String url = web.getUrl();
        if (url != null && url.contains("/index.html")) js("window.FifiExt&&FifiExt.back()"); // no jogo: pausa / volta nos menus
        else if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    // ---------- controles de videogame ----------
    static class Pad {
        int keys, axes, last = -1, slot = -1;
        String name;
    }

    static boolean isPad(InputDevice d) {
        if (d == null || d.isVirtual()) return false;
        int s = d.getSources();
        return (s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    static int keyBit(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: return UP;
            case KeyEvent.KEYCODE_DPAD_DOWN: return DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT: return LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return RIGHT;
            case KeyEvent.KEYCODE_BUTTON_A: case KeyEvent.KEYCODE_DPAD_CENTER: return PUNCH;
            case KeyEvent.KEYCODE_BUTTON_B: case KeyEvent.KEYCODE_BUTTON_SELECT: case KeyEvent.KEYCODE_BACK: return KICK;
            case KeyEvent.KEYCODE_BUTTON_X: case KeyEvent.KEYCODE_BUTTON_L1: case KeyEvent.KEYCODE_BUTTON_L2: return POWER;
            case KeyEvent.KEYCODE_BUTTON_Y: case KeyEvent.KEYCODE_BUTTON_R1: case KeyEvent.KEYCODE_BUTTON_R2: return SUPER;
            case KeyEvent.KEYCODE_BUTTON_START: case KeyEvent.KEYCODE_MENU: return START_BTN;
            default: return 0;
        }
    }

    Pad pad(InputDevice d) {
        Pad p = pads.get(d.getId());
        if (p == null) {
            p = new Pad();
            p.name = shortName(d.getName());
            pads.put(d.getId(), p);
        }
        return p;
    }

    static String shortName(String n) {
        if (n == null) return "CONTROLE";
        String l = n.toLowerCase();
        if (l.contains("xbox")) return "XBOX";
        if (l.contains("dualsense") || l.contains("dualshock") || l.contains("wireless controller") || l.contains("playstation")) return "PLAYSTATION";
        if (l.contains("pro controller") || l.contains("joy-con") || l.contains("nintendo")) return "NINTENDO";
        if (l.contains("8bitdo")) return "8BITDO";
        n = n.toUpperCase().replaceAll("[^A-Z0-9 ]", " ").replaceAll("\\s+", " ").trim();
        return n.isEmpty() ? "CONTROLE" : (n.length() > 19 ? n.substring(0, 19) : n);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        boolean volume = code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_MUTE;
        if (!volume && isPad(e.getDevice())) {
            int bit = keyBit(code);
            if (bit == 0) return true;
            Pad p = pad(e.getDevice());
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                if (p.slot < 0) p.slot = slots.take("gp" + e.getDeviceId(), p.name);
                p.keys |= bit;
            } else if (e.getAction() == KeyEvent.ACTION_UP) p.keys &= ~bit;
            push(p);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (isPad(e.getDevice()) && e.getAction() == MotionEvent.ACTION_MOVE
                && (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            Pad p = pad(e.getDevice());
            float x = e.getAxisValue(MotionEvent.AXIS_X), y = e.getAxisValue(MotionEvent.AXIS_Y);
            float hx = e.getAxisValue(MotionEvent.AXIS_HAT_X), hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            float lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
            float rt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
            int a = 0;
            if (x < -0.5f || hx < -0.5f) a |= LEFT;
            if (x > 0.5f || hx > 0.5f) a |= RIGHT;
            if (y < -0.6f || hy < -0.5f) a |= UP;
            if (y > 0.6f || hy > 0.5f) a |= DOWN;
            if (lt > 0.5f) a |= POWER;
            if (rt > 0.5f) a |= SUPER;
            // direcional e gatilhos também conectam o controle (o analógico não, por causa de folga)
            if (p.slot < 0 && (a & ~(UP | DOWN | LEFT | RIGHT)) != 0 || p.slot < 0 && (Math.abs(hx) > 0.5f || Math.abs(hy) > 0.5f))
                p.slot = slots.take("gp" + e.getDeviceId(), p.name);
            p.axes = a;
            push(p);
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    void push(Pad p) {
        int bits = p.keys | p.axes;
        if (p.slot < 0 || bits == p.last) return;
        p.last = bits;
        slots.bits(p.slot, bits);
    }

    final InputManager.InputDeviceListener devices = new InputManager.InputDeviceListener() {
        public void onInputDeviceAdded(int id) { }
        public void onInputDeviceChanged(int id) { }
        public void onInputDeviceRemoved(int id) {
            Pad p = pads.remove(id);
            if (p != null && p.slot >= 0) slots.free("gp" + id);
        }
    };

    // ---------- quem está em cada jogador (controles e celulares de fora) ----------
    /** P2 é ocupado primeiro (o dono do celular joga pelo toque, que é o P1); depois o P1. */
    class Slots {
        final String[] owner = new String[2], name = new String[2];
        final int[] bits = new int[2];
        final long[] seen = new long[2];
        final boolean[] stale = new boolean[2];

        synchronized int take(String key, String n) {
            for (int i = 0; i < 2; i++) if (key.equals(owner[i])) return i;
            for (int i : new int[] { 1, 0 }) {
                if (owner[i] == null) {
                    owner[i] = key; name[i] = n; bits[i] = 0; seen[i] = SystemClock.uptimeMillis(); stale[i] = false;
                    js("window.FifiExt&&FifiExt.slot(" + i + ",'" + jsq(n) + "')");
                    return i;
                }
            }
            return -1;
        }

        synchronized void free(String key) {
            for (int i = 0; i < 2; i++) {
                if (key.equals(owner[i])) {
                    owner[i] = null; bits[i] = 0;
                    js("window.FifiExt&&(FifiExt.input(" + i + ",0),FifiExt.slot(" + i + ",null))");
                }
            }
        }

        synchronized void bits(int i, int b) {
            if (owner[i] == null) return;
            bits[i] = b; seen[i] = SystemClock.uptimeMillis(); stale[i] = false;
            js("window.FifiExt&&FifiExt.input(" + i + "," + b + ")");
        }

        /** O jogo abriu (ou recarregou): manda de novo quem está conectado. */
        synchronized void resend() {
            for (int i = 0; i < 2; i++)
                if (owner[i] != null) js("window.FifiExt&&(FifiExt.slot(" + i + ",'" + jsq(name[i]) + "'),FifiExt.input(" + i + "," + bits[i] + "))");
        }

        /** Celular Bluetooth que parou de mandar sinal: solta os botões (evita personagem andando sozinho). */
        synchronized void check() {
            long now = SystemClock.uptimeMillis();
            for (int i = 0; i < 2; i++)
                if (owner[i] != null && owner[i].startsWith("bt") && !stale[i] && now - seen[i] > 1500) {
                    stale[i] = true;
                    js("window.FifiExt&&FifiExt.input(" + i + ",0)");
                }
        }
    }

    final Runnable watchdog = new Runnable() {
        public void run() { slots.check(); ui.postDelayed(this, 500); }
    };

    void js(final String code) {
        ui.post(() -> { if (web != null) web.evaluateJavascript("try{" + code + "}catch(e){}", null); });
    }

    static String jsq(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ");
    }

    // ---------- Bluetooth ----------
    BluetoothAdapter adapter() { return BluetoothAdapter.getDefaultAdapter(); }

    boolean btAllowed() {
        return Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    void askBt() {
        if (Build.VERSION.SDK_INT >= 31) ui.post(() -> requestPermissions(new String[] { Manifest.permission.BLUETOOTH_CONNECT }, REQ_BT));
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code != REQ_BT) return;
        boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
        if (ok && wantHost) startHost();
        js("window.FifiBT&&FifiBT.perm(" + ok + ")");
    }

    /** Celular do jogo: espera até 2 celulares com o app no modo "ser controle". */
    synchronized void startHost() {
        BluetoothAdapter a = adapter();
        if (a == null || !btAllowed() || hostThread != null) return;
        hostThread = new Thread(() -> {
            while (true) {
                try {
                    if (hostSocket == null) hostSocket = a.listenUsingInsecureRfcommWithServiceRecord("Fifi Fighters", SERVICE);
                    BluetoothSocket s = hostSocket.accept();
                    serveClient(s);
                } catch (Exception e) {
                    // Bluetooth desligado ou servidor fechado: tenta abrir de novo em alguns segundos
                    try { if (hostSocket != null) hostSocket.close(); } catch (IOException ignored) { }
                    hostSocket = null;
                    if (hostThread == null) return;
                    SystemClock.sleep(4000);
                }
            }
        }, "bt-host");
        hostThread.setDaemon(true);
        hostThread.start();
    }

    synchronized void stopHost() {
        hostThread = null;
        try { if (hostSocket != null) hostSocket.close(); } catch (IOException ignored) { }
        hostSocket = null;
    }

    void serveClient(final BluetoothSocket s) {
        new Thread(() -> {
            String key = "bt" + (++btCount);
            String n = "CELULAR";
            try { String dn = s.getRemoteDevice().getName(); if (dn != null && !dn.isEmpty()) n = shortName(dn); } catch (SecurityException ignored) { }
            int slot = -1;
            try {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                slot = slots.take(key, n);
                if (slot < 0) { out.write(new byte[] { (byte) 0xF3 }); out.flush(); SystemClock.sleep(500); s.close(); return; }
                out.write(new byte[] { (byte) 0xF2, (byte) slot });
                out.flush();
                // mensagens de 3 bytes: 0xF1, botões (8 primeiros bits), botões (bit 9 = start)
                while (true) {
                    int b = in.read();
                    if (b < 0) break;
                    if (b != 0xF1) continue;
                    int lo = in.read(), hi = in.read();
                    if (lo < 0 || hi < 0) break;
                    slots.bits(slot, lo | (hi << 8));
                }
            } catch (IOException ignored) {
            } finally {
                try { s.close(); } catch (IOException ignored) { }
                if (slot >= 0) slots.free(key);
            }
        }, "bt-client").start();
    }

    /** Celular controle: conecta no celular do jogo (pareado). */
    void connectTo(final String address) {
        closeClient(false);
        new Thread(() -> {
            BluetoothAdapter a = adapter();
            try {
                if (a == null) throw new IOException("sem bluetooth");
                try { a.cancelDiscovery(); } catch (SecurityException ignored) { }
                BluetoothSocket s = a.getRemoteDevice(address).createInsecureRfcommSocketToServiceRecord(SERVICE);
                s.connect();
                synchronized (this) { clientSocket = s; clientOut = s.getOutputStream(); }
                js("window.FifiBT&&FifiBT.connected()");
                InputStream in = s.getInputStream();
                while (true) {
                    int b = in.read();
                    if (b < 0) break;
                    if (b == 0xF2) { int p = in.read(); if (p < 0) break; js("window.FifiBT&&FifiBT.slot(" + p + ")"); }
                    else if (b == 0xF3) { js("window.FifiBT&&FifiBT.failed()"); break; }
                }
                closeClient(true);
            } catch (Exception e) {
                closeClient(false);
                js("window.FifiBT&&FifiBT.failed()");
            }
        }, "bt-connect").start();
    }

    synchronized void closeClient(boolean tell) {
        boolean was = clientSocket != null;
        try { if (clientSocket != null) clientSocket.close(); } catch (IOException ignored) { }
        clientSocket = null; clientOut = null;
        if (tell && was) js("window.FifiBT&&FifiBT.closed()");
    }

    synchronized void sendBits(int bits) {
        if (clientOut == null) return;
        try {
            clientOut.write(new byte[] { (byte) 0xF1, (byte) (bits & 0xFF), (byte) ((bits >> 8) & 0xFF) });
            clientOut.flush();
        } catch (IOException e) {
            closeClient(true);
        }
    }

    // ---------- o que o jogo pode chamar (window.FifiNative) ----------
    class Bridge {
        @JavascriptInterface public void btHostStart() {
            wantHost = true;
            if (btAllowed()) startHost(); else askBt();
        }

        @JavascriptInterface public String btPermission() { return btAllowed() ? "ok" : "need"; }

        @JavascriptInterface public void btRequestPermission() { askBt(); }

        /** Celulares (e tablets) pareados, como JSON: [{name, address}]. */
        @JavascriptInterface public String btPaired() {
            BluetoothAdapter a = adapter();
            if (a == null || !btAllowed()) return "[]";
            StringBuilder phones = new StringBuilder(), all = new StringBuilder();
            try {
                Set<BluetoothDevice> set = a.getBondedDevices();
                for (BluetoothDevice d : set) {
                    String item = "{\"name\":\"" + jsonq(d.getName()) + "\",\"address\":\"" + d.getAddress() + "\"}";
                    all.append(all.length() > 0 ? "," : "").append(item);
                    BluetoothClass c = d.getBluetoothClass();
                    int major = c == null ? -1 : c.getMajorDeviceClass();
                    if (major == BluetoothClass.Device.Major.PHONE || major == BluetoothClass.Device.Major.COMPUTER)
                        phones.append(phones.length() > 0 ? "," : "").append(item);
                }
            } catch (SecurityException e) {
                return "[]";
            }
            return "[" + (phones.length() > 0 ? phones : all) + "]";
        }

        @JavascriptInterface public void btConnect(String address) { connectTo(address); }

        @JavascriptInterface public void btSend(int bits) { sendBits(bits); }

        @JavascriptInterface public void btDisconnect() { closeClient(false); }

        @JavascriptInterface public void openBtSettings() {
            ui.post(() -> { try { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); } catch (Exception ignored) { } });
        }

        @JavascriptInterface @SuppressWarnings("deprecation") public void vibrate(int ms) {
            try { ((Vibrator) getSystemService(Context.VIBRATOR_SERVICE)).vibrate(Math.max(5, Math.min(ms, 200))); } catch (Exception ignored) { }
        }
    }

    static String jsonq(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(' ');
            else b.append(c);
        }
        return b.toString();
    }
}
