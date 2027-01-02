package com.prince.caster;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {
    private static final int REQ_PROJECTION = 10;
    private static final int REQ_PERMS = 11;
    private static final int GOLD = 0xFFF5C542;
    private static final int DARK = 0xFF101426;
    private static final int CARD = 0xFF1C2240;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout root;
    private LinearLayout hostList;
    private TextView status;
    private Button shareButton;
    private RadioGroup quality;
    private EditText ipField;
    private EditText pinField;
    private String pin;
    private int screen;
    private DatagramSocket udp;
    private WifiManager.MulticastLock multicast;
    private final Map<String, String> hosts = new LinkedHashMap<>();
    private final Map<String, Long> seen = new LinkedHashMap<>();

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            if (screen == 1) updateShare();
            if (screen == 2) updateHosts();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        pin = prefs.getString("pin", null);
        if (pin == null) {
            pin = String.format("%04d", new SecureRandom().nextInt(10000));
            prefs.edit().putString("pin", pin).apply();
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(DARK);
        scroll.setFillViewport(true);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(40), dp(20), dp(24));
        scroll.addView(root);
        setContentView(scroll);
        askPermissions();
        if (ShareService.running) showShare();
        else showHome();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(refresh);
        if (screen == 2) startDiscovery();
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refresh);
        stopDiscovery();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (screen != 0) showHome();
        else super.onBackPressed();
    }

    private void askPermissions() {
        List<String> p = new ArrayList<>();
        p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        p.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        p.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
        requestPermissions(p.toArray(new String[0]), REQ_PERMS);
    }

    // ---------- Ecrans ----------

    private void reset(int s) {
        screen = s;
        stopDiscovery();
        root.removeAllViews();
        text("Prince Caster", 30, GOLD, true);
        status = text("", 14, Color.LTGRAY, false);
    }

    private void showHome() {
        reset(0);
        status.setText("Partage d'écran sans Internet\n" + wifiName());
        button("📤  Partager mon écran", true, v -> showShare());
        button("📥  Recevoir un écran", true, v -> showReceive());
        button("Réglages Wi-Fi", false, v -> startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        button("Point d'accès (hotspot)", false, v -> startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS)));
        text("Tous les téléphones doivent être sur le même Wi-Fi, ou sur le point d'accès de l'un d'eux.",
                13, Color.GRAY, false);
    }

    private void showShare() {
        reset(1);
        text("Code PIN : " + pin, 34, Color.WHITE, true);
        text("Qualité", 16, Color.LTGRAY, false);
        quality = new RadioGroup(this);
        String[] names = {"Fluide (connexion faible, beaucoup de téléphones)", "Équilibrée", "HD"};
        for (int i = 0; i < names.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(100 + i);
            r.setText(names[i]);
            r.setTextColor(Color.WHITE);
            quality.addView(r);
        }
        quality.check(101);
        root.addView(quality);
        CheckBox control = new CheckBox(this);
        control.setText("Autoriser le contrôle depuis le PC");
        control.setTextColor(Color.WHITE);
        control.setChecked(ShareService.allowControl);
        control.setOnCheckedChangeListener((v, on) -> {
            ShareService.allowControl = on;
            if (on && ControlService.instance == null) {
                Toast.makeText(this, "Activez aussi « Prince Caster - contrôle » dans Accessibilité",
                        Toast.LENGTH_LONG).show();
            }
        });
        root.addView(control, params());
        button("Réglages d'accessibilité", false,
                v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        shareButton = button("", true, v -> toggleShare());
        button("Retour", false, v -> showHome());
        updateShare();
    }

    private void updateShare() {
        boolean on = ShareService.running;
        shareButton.setText(on ? "⏹  Arrêter le partage" : "▶  Démarrer le partage");
        List<String> ips = Net.localIps();
        String msg = wifiName() + "\nAdresse IP : "
                + (ips.isEmpty() ? "aucune (activez Wi-Fi ou hotspot)" : String.join(", ", ips));
        if (on) msg += "\n● En direct : " + ShareService.viewers + " téléphone(s) connecté(s)";
        if (ShareService.allowControl) {
            msg += ControlService.instance == null
                    ? "\n⚠ Contrôle : à activer dans Accessibilité"
                    : "\n⚠ Contrôle à distance AUTORISÉ";
        }
        if (ShareService.error != null) msg += "\n" + ShareService.error;
        status.setText(msg);
    }

    private void toggleShare() {
        if (ShareService.running) {
            startService(new Intent(this, ShareService.class).setAction(ShareService.STOP));
        } else {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request != REQ_PROJECTION || result != RESULT_OK || data == null) return;
        int q = Math.max(0, quality.getCheckedRadioButtonId() - 100);
        int[] edges = {960, 1280, 1920};
        int[] rates = {2_000_000, 5_000_000, 10_000_000};
        Intent i = new Intent(this, ShareService.class)
                .putExtra("code", result)
                .putExtra("data", data)
                .putExtra("pin", pin)
                .putExtra("edge", edges[q])
                .putExtra("bitrate", rates[q]);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    private void showReceive() {
        reset(2);
        status.setText(wifiName() + "\nRecherche des téléphones…");
        pinField = field("Code PIN (4 chiffres)", InputType.TYPE_CLASS_NUMBER);
        hostList = new LinearLayout(this);
        hostList.setOrientation(LinearLayout.VERTICAL);
        root.addView(hostList);
        text("Ou saisir l'adresse IP :", 14, Color.LTGRAY, false);
        ipField = field("ex. 192.168.43.1", InputType.TYPE_CLASS_TEXT);
        ipField.setText(getPreferences(MODE_PRIVATE).getString("ip", ""));
        button("Se connecter", true, v -> connect(ipField.getText().toString().trim()));
        button("Retour", false, v -> showHome());
        hosts.clear();
        seen.clear();
        startDiscovery();
    }

    private void connect(String ip) {
        String code = pinField.getText().toString().trim();
        if (ip.isEmpty() || code.length() != 4) {
            Toast.makeText(this, "Entrez le code PIN à 4 chiffres et choisissez un téléphone",
                    Toast.LENGTH_LONG).show();
            return;
        }
        getPreferences(MODE_PRIVATE).edit().putString("ip", ip).apply();
        startActivity(new Intent(this, ViewerActivity.class).putExtra("ip", ip).putExtra("pin", code));
    }

    // ---------- Detection automatique ----------

    private void startDiscovery() {
        if (udp != null) return;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            multicast = wm.createMulticastLock("caster:find");
            multicast.acquire();
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(Net.UDP_PORT));
            udp = s;
            new Thread(() -> {
                byte[] buf = new byte[256];
                while (!s.isClosed()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        s.receive(p);
                        String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                        if (!msg.startsWith(Net.BEACON)) continue;
                        String ip = p.getAddress().getHostAddress();
                        String name = msg.substring(Net.BEACON.length());
                        ui.post(() -> {
                            hosts.put(ip, name);
                            seen.put(ip, System.currentTimeMillis());
                        });
                    } catch (Exception e) {
                        return;
                    }
                }
            }).start();
        } catch (Exception e) {
            status.setText("Détection automatique indisponible : utilisez l'adresse IP.");
        }
    }

    private void stopDiscovery() {
        if (udp != null) {
            udp.close();
            udp = null;
        }
        if (multicast != null && multicast.isHeld()) multicast.release();
        multicast = null;
    }

    private void updateHosts() {
        long limit = System.currentTimeMillis() - 4000;
        hostList.removeAllViews();
        for (Map.Entry<String, String> e : hosts.entrySet()) {
            Long t = seen.get(e.getKey());
            if (t == null || t < limit) continue;
            String ip = e.getKey();
            Button b = make("📱  " + e.getValue() + "  (" + ip + ")", true);
            b.setOnClickListener(v -> connect(ip));
            hostList.addView(b, params());
        }
    }

    // ---------- Outils ----------

    @SuppressWarnings("deprecation")
    private String wifiName() {
        // La localisation sert uniquement a lire le nom du reseau Wi-Fi.
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "Wi-Fi : autorisez la localisation pour voir son nom";
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        WifiInfo info = wm.getConnectionInfo();
        String s = info == null ? null : info.getSSID();
        if (s == null || s.contains("unknown ssid")) return "Wi-Fi : nom non disponible (hotspot ou localisation éteinte)";
        return "Wi-Fi : " + s.replace("\"", "");
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams params() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(12);
        return p;
    }

    private TextView text(String s, int size, int color, boolean center) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (center) t.setGravity(Gravity.CENTER);
        root.addView(t, params());
        return t;
    }

    private Button make(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(17);
        b.setTextColor(primary ? DARK : Color.WHITE);
        b.setPadding(dp(12), dp(16), dp(12), dp(16));
        GradientDrawable g = new GradientDrawable();
        g.setColor(primary ? GOLD : CARD);
        g.setCornerRadius(dp(16));
        b.setBackground(g);
        return b;
    }

    private Button button(String label, boolean primary, View.OnClickListener l) {
        Button b = make(label, primary);
        b.setOnClickListener(l);
        root.addView(b, params());
        return b;
    }

    private EditText field(String hint, int type) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(type);
        e.setSingleLine(true);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(Color.GRAY);
        root.addView(e, params());
        return e;
    }
}
