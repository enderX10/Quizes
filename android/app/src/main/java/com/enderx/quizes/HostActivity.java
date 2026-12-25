package com.enderx.quizes;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InterfaceAddress;
import java.util.Scanner;

/** The host's side: the gallery with quiz and theme creators, and the game running on this phone. */
public class HostActivity extends Activity {
    private static final String STUDIO_URL = "file:///android_asset/studio.html";
    private static final int PICK_FILES = 1;

    private Library library;
    private FrameLayout root;
    private View leaveOverlay;
    private WebView studio;
    private WebView screen;     // the running game
    private GameServer server;
    private WifiManager.MulticastLock multicast;
    private ValueCallback<Uri[]> filePicker;

    @Override
    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.host);
        library = new Library(new File(getFilesDir(), "library"));
        root = findViewById(R.id.host_root);
        leaveOverlay = findViewById(R.id.end_overlay);
        findViewById(R.id.keep_hosting).setOnClickListener(v -> leaveOverlay.setVisibility(View.GONE));
        findViewById(R.id.end_game).setOnClickListener(v -> endGame());
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            MainActivity.applyInsets(root, insets);
            return insets;
        });
        // Lets the phone hear other phones that ask the whole network for games.
        multicast = getApplicationContext().getSystemService(WifiManager.class).createMulticastLock("quizes");
        multicast.setReferenceCounted(false);

        studio = new WebView(this);
        studio.getSettings().setJavaScriptEnabled(true);
        studio.addJavascriptInterface(new Bridge(), "Phone");   // only our own page is ever loaded here
        studio.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }
        });
        studio.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                return pickFiles(callback, params);
            }
        });
        root.addView(studio, 0);
        studio.loadUrl(STUDIO_URL);
    }

    // ---------- Choosing images and music ----------

    private boolean pickFiles(ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params) {
        if (filePicker != null) filePicker.onReceiveValue(null);
        filePicker = callback;
        String[] types = params.getAcceptTypes();
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(types.length > 0 && !types[0].isEmpty() ? types[0] : "*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                        params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE);
        try {
            startActivityForResult(pick, PICK_FILES);
        } catch (ActivityNotFoundException e) {
            filePicker = null;
            return false;
        }
        return true;
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_FILES || filePicker == null) return;
        Uri[] chosen = null;
        if (result == RESULT_OK && data != null) {
            ClipData many = data.getClipData();
            if (many != null) {
                chosen = new Uri[many.getItemCount()];
                for (int i = 0; i < chosen.length; i++) chosen[i] = many.getItemAt(i).getUri();
            } else if (data.getData() != null) {
                chosen = new Uri[]{data.getData()};
            }
        }
        filePicker.onReceiveValue(chosen);
        filePicker = null;
    }

    // ---------- Running the game ----------

    @SuppressLint("SetJavaScriptEnabled")
    private void openGame(GameServer started) {
        if (isDestroyed() || server != null) {
            started.close();
            return;
        }
        server = started;
        multicast.acquire();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        screen = new WebView(this);
        screen.getSettings().setJavaScriptEnabled(true);
        screen.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if ("/setup".equals(request.getUrl().getPath())) endGame();     // the NEW GAME button
                return true;
            }
        });
        root.addView(screen, 1);
        studio.setVisibility(View.GONE);
        screen.loadUrl(server.hostUrl());
    }

    private void endGame() {
        leaveOverlay.setVisibility(View.GONE);
        if (server == null) return;
        server.close();
        server = null;
        multicast.release();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root.removeView(screen);
        screen.destroy();
        screen = null;
        studio.setVisibility(View.VISIBLE);
    }

    @Override
    @SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (leaveOverlay.getVisibility() == View.VISIBLE) {
            leaveOverlay.setVisibility(View.GONE);
        } else if (server != null) {
            leaveOverlay.setVisibility(View.VISIBLE);
        } else {
            studio.evaluateJavascript("onBack()", handled -> {
                if (!"true".equals(handled)) finish();
            });
        }
    }

    @Override
    protected void onPause() {
        studio.evaluateJavascript("keepDraft()", null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        endGame();
        root.removeView(studio);
        studio.destroy();
        super.onDestroy();
    }

    /** What the gallery page can ask the phone to do. Called off the main thread. */
    private final class Bridge {
        @JavascriptInterface
        public String list(String kind) {
            return library.list(kind).toString();
        }

        @JavascriptInterface
        public String load(String kind, String id) {
            try {
                return library.load(kind, id);
            } catch (IOException e) {
                return "";
            }
        }

        /** Returns the id, or nothing when saving failed. */
        @JavascriptInterface
        public String save(String kind, String id, String data, String info) {
            try {
                return library.save(kind, id, data, info);
            } catch (IOException e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean remove(String kind, String id) {
            return library.delete(kind, id);
        }

        @JavascriptInterface
        public String draft() {
            return library.draft();
        }

        @JavascriptInterface
        public void setDraft(String text) {
            try {
                library.setDraft(text);
            } catch (IOException ignored) {
                // The work itself is still open on the screen.
            }
        }

        @JavascriptInterface
        public String language() {
            return library.language();
        }

        /** Chooses a language; nothing means English. Returns false when saving failed. */
        @JavascriptInterface
        public boolean setLanguage(String text) {
            try {
                library.setLanguage(text);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        /** The Polish texts that come with the app. */
        @JavascriptInterface
        public String polish() {
            try (InputStream in = getAssets().open("Polski.json"); Scanner text = new Scanner(in, "UTF-8")) {
                return text.useDelimiter("\\A").next();
            } catch (IOException e) {
                return "";
            }
        }

        private JSONObject texts() throws JSONException {
            String language = library.language();
            return language.isEmpty() ? new JSONObject() : new JSONObject(language).getJSONObject("texts");
        }

        /** This phone's address for players, or nothing when it is on no network. */
        @JavascriptInterface
        public String address() {
            InterfaceAddress a = GameServer.localAddress();
            return a == null ? "" : a.getAddress().getHostAddress();
        }

        /** Goes back to choosing between host and player. */
        @JavascriptInterface
        public void close() {
            runOnUiThread(HostActivity.this::finish);
        }

        @JavascriptInterface
        public void networkSettings() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
                } catch (ActivityNotFoundException ignored) {
                    // The player can still open them by hand.
                }
            });
        }

        /** Starts the game. Returns an error message, or nothing when it worked. */
        @JavascriptInterface
        public String host(String quiz, String theme) {
            try {
                GameServer started = new GameServer(name -> getAssets().open(name),
                        new JSONObject(library.load("quizzes", quiz)),
                        theme.isEmpty() ? null : new JSONObject(library.load("themes", theme)), texts());
                runOnUiThread(() -> openGame(started));
                return "";
            } catch (IOException | JSONException | IllegalArgumentException e) {
                return "Could not start the game: " + e.getMessage();
            }
        }
    }
}
