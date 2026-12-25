package com.enderx.quizes;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.net.ConnectivityManager;
import android.net.MacAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Finds the game's Wi-Fi, joins it and shows the game page. Hosting is in HostActivity. */
public class MainActivity extends Activity {
    private static final String DEMO_URL = "file:///android_asset/demo.html";
    // The same as in settings.json on the Raspberry Pi.
    private static final String DEFAULT_SSID = "Quiz";
    private static final String DEFAULT_PASSWORD = "quizes2026";
    private static final int WIFI_TIMEOUT_MS = 60_000;
    private static final int KNOWN_TIMEOUT_MS = 20_000;
    private static final int RECONNECT_MS = 90_000;   // how long we try to return to a running game

    private final ExecutorService background = Executors.newSingleThreadExecutor();
    private ConnectivityManager cm;
    private SharedPreferences prefs;
    private ConnectivityManager.NetworkCallback wifiCallback;
    private int attempt;        // grows with every attempt; outdated results are ignored
    private volatile String gameUrl;
    private long lostAt;

    private FrameLayout root;
    private View start;
    private View progress;
    private TextView status;
    private View rolePanel;
    private View homePanel;
    private View settingsPanel;
    private View leaveOverlay;
    private EditText ssidField;
    private EditText passwordField;
    private EditText addressField;
    private volatile WebView web;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.main);
        cm = getSystemService(ConnectivityManager.class);
        prefs = getSharedPreferences("connection", MODE_PRIVATE);
        root = findViewById(R.id.root);
        start = findViewById(R.id.start);
        progress = findViewById(R.id.progress);
        status = findViewById(R.id.status);
        rolePanel = findViewById(R.id.role_panel);
        homePanel = findViewById(R.id.home_panel);
        settingsPanel = findViewById(R.id.settings_panel);
        leaveOverlay = findViewById(R.id.leave_overlay);
        ssidField = findViewById(R.id.ssid);
        passwordField = findViewById(R.id.password);
        addressField = findViewById(R.id.address);
        findViewById(R.id.player).setOnClickListener(v -> choosePlayer());
        findViewById(R.id.host).setOnClickListener(v -> startActivity(new Intent(this, HostActivity.class)));
        findViewById(R.id.connect).setOnClickListener(v -> connect());
        findViewById(R.id.demo).setOnClickListener(v -> openPage(DEMO_URL));
        findViewById(R.id.settings).setOnClickListener(v -> openSettings());
        findViewById(R.id.save).setOnClickListener(v -> saveSettings());
        findViewById(R.id.cancel).setOnClickListener(v -> closeSettings());
        findViewById(R.id.stay).setOnClickListener(v -> leaveOverlay.setVisibility(View.GONE));
        findViewById(R.id.leave).setOnClickListener(v -> leaveGame());
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            applyInsets(root, insets);
            return insets;
        });
    }

    private void choosePlayer() {
        rolePanel.setVisibility(View.GONE);
        homePanel.setVisibility(View.VISIBLE);
        connect();
    }

    private void chooseRole() {
        attempt++;
        releaseWifi();
        homePanel.setVisibility(View.GONE);
        rolePanel.setVisibility(View.VISIBLE);
    }

    /** Keeps content clear of the system bars, camera cutout and keyboard. */
    @SuppressWarnings("deprecation")
    static void applyInsets(View root, WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            root.setPadding(i.left, i.top, i.right, i.bottom);
        } else {
            root.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
        }
    }

    // ---------- Connecting ----------

    private void connect() {
        releaseWifi();
        int current = ++attempt;
        String address = prefs.getString("address", "");
        Network active = wifiNetwork();
        showStatus(true, getString(R.string.status_searching));
        background.execute(() -> {
            if (!address.isEmpty()) {
                boolean ok = ServerFinder.isGame(null, address);
                finishAttempt(current, () -> {
                    if (ok) openPage(address);
                    else showStatus(false, getString(R.string.status_bad_address, address));
                });
                return;
            }
            // The phone may already be on the game's network, e.g. joined with the QR code.
            String found = active == null ? null : ServerFinder.find(cm, active);
            finishAttempt(current, () -> {
                if (found == null) requestGameWifi(current);
                else if (cm.bindProcessToNetwork(active)) {
                    openPage(found);
                    followWifi(current);
                }
            });
        });
    }

    /** The Wi-Fi the phone is on. A hotspot without internet isn't the active network, so look at all of them. */
    @SuppressWarnings("deprecation")
    private Network wifiNetwork() {
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return network;
        }
        return null;
    }

    /** When Wi-Fi drops and returns, the system creates a new network that we must switch to. */
    private void followWifi(int current) {
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        wifiCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                background.execute(() -> {
                    String found = findGame(network);
                    finishAttempt(current, () -> {
                        // The page stays open and reconnects to the game by itself.
                        if (found != null && cm.bindProcessToNetwork(network)) openPage(found);
                    });
                });
            }

            @Override
            public void onLost(Network network) {
                // While bound to a network that is gone, the app can't use any other.
                finishAttempt(current, () -> {
                    if (network.equals(cm.getBoundNetworkForProcess())) cm.bindProcessToNetwork(null);
                });
            }
        };
        cm.registerNetworkCallback(request, wifiCallback);
    }

    /** The network address and the server may need a moment after connecting. */
    private String findGame(Network network) {
        String playing = web != null ? gameUrl : null;
        String found = null;
        for (int i = 0; i < 5 && found == null; i++) {
            if (i > 0) pause();
            // During a game return to the same server, not to any other one on the network.
            if (playing == null) found = ServerFinder.find(cm, network);
            else if (ServerFinder.isGame(network, playing)) found = playing;
        }
        return found;
    }

    private void requestGameWifi(int current) {
        requestGameWifi(current, true);
    }

    private void requestGameWifi(int current, boolean useKnownDevice) {
        String ssid = prefs.getString("ssid", DEFAULT_SSID);
        String password = prefs.getString("password", DEFAULT_PASSWORD);
        // Android skips the permission prompt when we ask for the exact device approved before.
        String bssid = useKnownDevice ? prefs.getString("bssid", "") : "";
        NetworkRequest request;
        try {
            WifiNetworkSpecifier.Builder wifi = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (!password.isEmpty()) wifi.setWpa2Passphrase(password);
            if (!bssid.isEmpty()) wifi.setBssid(MacAddress.fromString(bssid));
            request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    // The game's network has no internet, so we must not require it.
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(wifi.build())
                    .build();
        } catch (IllegalArgumentException | IllegalStateException e) {
            showStatus(false, getString(R.string.status_bad_settings));
            return;
        }
        showStatus(true, getString(R.string.status_wifi, ssid));
        long requestedAt = SystemClock.elapsedRealtime();
        wifiCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                background.execute(() -> {
                    String url = findGame(network);
                    if (url != null) rememberDevice(network, url, ssid);
                    finishAttempt(current, () -> {
                        if (url != null && cm.bindProcessToNetwork(network)) {
                            openPage(url);
                        } else {
                            closePage();
                            releaseWifi();
                            showStatus(false, getString(R.string.status_no_game));
                        }
                    });
                });
            }

            @Override
            public void onUnavailable() {
                finishAttempt(current, () -> {
                    boolean wasPlaying = web != null;
                    long now = SystemClock.elapsedRealtime();
                    releaseWifi();
                    // An instant refusal means Wi-Fi is off, not that the player said no.
                    if (wasPlaying && now - requestedAt < 1000 && now - lostAt < RECONNECT_MS) {
                        root.postDelayed(() -> finishAttempt(current, () -> requestGameWifi(current)), 2000);
                        return;
                    }
                    if (!wasPlaying && !bssid.isEmpty() && now - requestedAt >= 1000) {
                        requestGameWifi(current, false);    // maybe the game runs on another device now
                        return;
                    }
                    closePage();
                    showStatus(false, wasPlaying ? getString(R.string.status_lost)
                            : getString(R.string.status_no_wifi, ssid));
                });
            }

            @Override
            public void onLost(Network network) {
                finishAttempt(current, () -> {
                    // The game stays on screen while we look for the same network again.
                    lostAt = SystemClock.elapsedRealtime();
                    releaseWifi();
                    requestGameWifi(current);
                });
            }
        };
        cm.requestNetwork(request, wifiCallback, bssid.isEmpty() || web != null ? WIFI_TIMEOUT_MS : KNOWN_TIMEOUT_MS);
    }

    private void rememberDevice(Network network, String url, String ssid) {
        JSONObject server = ServerFinder.ping(network, url);
        if (server == null || !ssid.equals(server.optString("wifi_name"))) return;
        try {
            prefs.edit().putString("bssid", MacAddress.fromString(server.optString("bssid")).toString()).apply();
        } catch (IllegalArgumentException ignored) {
            // This server doesn't run its own Wi-Fi.
        }
    }

    private static void pause() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void finishAttempt(int number, Runnable action) {
        runOnUiThread(() -> {
            if (number == attempt && !isDestroyed()) action.run();
        });
    }

    private void releaseWifi() {
        cm.bindProcessToNetwork(null);
        if (wifiCallback != null) {
            cm.unregisterNetworkCallback(wifiCallback);
            wifiCallback = null;
        }
    }

    private void showStatus(boolean busy, String text) {
        progress.setVisibility(busy ? View.VISIBLE : View.INVISIBLE);
        status.setText(text);
    }

    // ---------- Game ----------

    private void openPage(String url) {
        openPage(url, url);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void openPage(String url, String fullUrl) {
        if (web != null && url.equals(gameUrl)) return;
        if (url.equals(DEMO_URL)) {
            attempt++;
            releaseWifi();
        }
        closePage();
        gameUrl = url;
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);   // the game keeps the nickname and unsent answer here
        s.setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri target = request.getUrl();
                Uri game = Uri.parse(gameUrl);
                boolean sameSite = String.valueOf(game.getScheme()).equals(target.getScheme())
                        && String.valueOf(game.getAuthority()).equals(String.valueOf(target.getAuthority()));
                if (!sameSite && !DEMO_URL.equals(gameUrl)) switchGame(target);
                return !sameSite;   // the app shows only game pages
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame() && view == web) {
                    leaveGame();
                    showStatus(false, getString(R.string.status_no_game));
                }
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        start.setVisibility(View.GONE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web.loadUrl(fullUrl);
    }

    /** The page sends the player to another game on the network; make sure it really is one. */
    private void switchGame(Uri target) {
        if (!"http".equals(target.getScheme()) || target.getAuthority() == null) return;
        int current = attempt;
        String base = "http://" + target.getAuthority();
        background.execute(() -> {
            if (ServerFinder.isGame(null, base)) {
                finishAttempt(current, () -> openPage(base, target.toString()));
            }
        });
    }

    private void closePage() {
        leaveOverlay.setVisibility(View.GONE);
        if (web == null) return;
        root.removeView(web);
        web.destroy();
        web = null;
        start.setVisibility(View.VISIBLE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void leaveGame() {
        attempt++;
        closePage();
        releaseWifi();
        showStatus(false, getString(R.string.status_ready));
    }

    @Override
    @SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (leaveOverlay.getVisibility() == View.VISIBLE) {
            leaveOverlay.setVisibility(View.GONE);
        } else if (settingsPanel.getVisibility() == View.VISIBLE) {
            closeSettings();
        } else if (web == null && homePanel.getVisibility() == View.VISIBLE) {
            chooseRole();
        } else if (web == null) {
            super.onBackPressed();
        } else if (DEMO_URL.equals(gameUrl)) {
            leaveGame();
        } else {
            leaveOverlay.setVisibility(View.VISIBLE);
            leaveOverlay.bringToFront();
        }
    }

    @Override
    protected void onDestroy() {
        attempt++;
        closePage();
        releaseWifi();
        background.shutdownNow();
        super.onDestroy();
    }

    // ---------- Settings ----------

    private void openSettings() {
        attempt++;      // stop the current search, so the game doesn't open over the settings
        releaseWifi();
        showStatus(false, getString(R.string.status_ready));
        ssidField.setText(prefs.getString("ssid", DEFAULT_SSID));
        passwordField.setText(prefs.getString("password", DEFAULT_PASSWORD));
        addressField.setText(prefs.getString("address", ""));
        homePanel.setVisibility(View.GONE);
        settingsPanel.setVisibility(View.VISIBLE);
    }

    private void closeSettings() {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0);
        settingsPanel.setVisibility(View.GONE);
        homePanel.setVisibility(View.VISIBLE);
    }

    private void saveSettings() {
        prefs.edit()
                .remove("bssid")
                .putString("ssid", ssidField.getText().toString().trim())
                .putString("password", passwordField.getText().toString())
                .putString("address", cleanAddress(addressField.getText().toString()))
                .apply();
        closeSettings();
        connect();
    }

    static String cleanAddress(String text) {
        String a = text.trim().replaceAll("/+$", "");
        if (a.isEmpty()) return "";
        return a.startsWith("http://") || a.startsWith("https://") ? a : "http://" + a;
    }
}
