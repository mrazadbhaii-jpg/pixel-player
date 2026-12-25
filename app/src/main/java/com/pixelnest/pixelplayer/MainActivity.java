package com.pixelnest.pixelplayer;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.database.Cursor;
import android.media.AudioManager;
import android.view.KeyEvent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends Activity {
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private static final int REQ_AUDIO = 41;
    private static final int REQ_FILE = 42;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE); // AUTO-UPDATE: app always loads live website, no reinstall for UI/feature updates
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW); // offline host is http on hotspot LAN
        web.setWebViewClient(new WebViewClient() {
            private boolean fellBack = false;
            @Override public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                // Offline fallback (bundled copy) only if live site unreachable; page itself jumps back online when net returns.
                if (req.isForMainFrame() && !fellBack) { fellBack = true; v.loadUrl("file:///android_asset/index.html"); }
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.setType("audio/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                startActivityForResult(Intent.createChooser(i, "Pick songs"), REQ_FILE);
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "PixelBridge");
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 43);
        }
        // Lock-screen / notification play-pause -> room control for everyone
        registerReceiver(controlReceiver, new IntentFilter(PlaybackService.ACTION_CONTROL),
                Build.VERSION.SDK_INT >= 33 ? Context.RECEIVER_NOT_EXPORTED : 0);
        web.clearCache(true);
        // timestamp = never a cached old UI; website update = app update automatically
        String url = "https://pixelplayer.pages.dev/?app=8&t=" + System.currentTimeMillis();
        Intent intent = getIntent();
        if (intent != null && intent.getData() != null) url = intent.getData().toString();
        web.loadUrl(url);
    }

    private String audioPermission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO
                                           : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private void sendSongsToWeb() {
        JSONArray arr = new JSONArray();
        try {
            String[] proj = {MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DURATION};
            Cursor c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj,
                    MediaStore.Audio.Media.DURATION + " > 10000", null,
                    MediaStore.Audio.Media.TITLE + " ASC");
            if (c != null) {
                while (c.moveToNext() && arr.length() < 300) {
                    JSONObject o = new JSONObject();
                    long id = c.getLong(0);
                    o.put("title", c.getString(1) == null ? "Song" : c.getString(1));
                    o.put("artist", c.getString(2) == null ? "" : c.getString(2));
                    o.put("duration", c.getLong(3));
                    o.put("uri", Uri.withAppendedPath(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, String.valueOf(id)).toString());
                    arr.put(o);
                }
                c.close();
            }
        } catch (Exception ignored) {}
        final String json = JSONObject.quote(arr.toString());
        runOnUiThread(() -> web.evaluateJavascript("window.onNativeSongs && window.onNativeSongs(" + json + ")", null));
    }

    private LocalServer localServer;
    public class Bridge {
        /** Offline Nearby: start hosting on this phone (hotspot LAN). */
        @JavascriptInterface public void startHost() {
            new Thread(() -> {
                try {
                    if (localServer == null) localServer = new LocalServer(MainActivity.this);
                    String ip = localServer.start();
                    runOnUiThread(() -> web.evaluateJavascript(
                            "window.onHostReady && window.onHostReady(" + JSONObject.quote(ip) + ")", null));
                } catch (Exception e) {
                    String msg = JSONObject.quote(String.valueOf(e.getMessage()));
                    runOnUiThread(() -> web.evaluateJavascript(
                            "window.onHostFailed && window.onHostFailed(" + msg + ")", null));
                }
            }).start();
        }

        /** Share room link through Android share sheet (never navigate WebView away). */
        @JavascriptInterface public void shareText(final String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain"); i.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(i, "Share room"));
            });
        }
        /** Room volume applied to this phone's music stream (no callback, so no loop). */
        @JavascriptInterface public void setVolume(final double frac) {
            runOnUiThread(() -> {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int target = (int) Math.round(Math.min(1, Math.max(0, frac)) * max);
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != target) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
                }
            });
        }

        /** Playing -> foreground service + wake lock (screen-off playback). Paused -> stop it. */
        @JavascriptInterface public void playbackState(final boolean playing, final String title) {
            runOnUiThread(() -> {
                Intent i = new Intent(MainActivity.this, PlaybackService.class);
                i.putExtra("title", title == null ? "Pixel Player" : title);
                if (playing) {
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
                } else {
                    stopService(i);
                }
            });
        }

        @JavascriptInterface public void stopHost() {
            new Thread(() -> { if (localServer != null) localServer.stop(); }).start();
        }
        /** Website asks for the phone's songs: request file/audio permission, then list them. */
        @JavascriptInterface public void requestSongs() {
            runOnUiThread(() -> {
                if (checkSelfPermission(audioPermission()) == PackageManager.PERMISSION_GRANTED) sendSongsToWeb();
                else requestPermissions(new String[]{audioPermission()}, REQ_AUDIO);
            });
        }

        /** Upload a chosen local song to the room so every phone can play it in sync. */
        @JavascriptInterface public void uploadSong(final String uriStr, final String uploadUrl) {
            new Thread(() -> {
                boolean ok = false; String msg = "";
                try {
                    Uri uri = Uri.parse(uriStr);
                    String type = getContentResolver().getType(uri);
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        byte[] buf = new byte[65536]; int n;
                        while ((n = in.read(buf)) > 0) {
                            bos.write(buf, 0, n);
                            if (bos.size() > 24 * 1024 * 1024) throw new Exception("max 24MB");
                        }
                    }
                    HttpURLConnection conn = (HttpURLConnection) new URL(uploadUrl).openConnection();
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setConnectTimeout(30000); conn.setReadTimeout(60000);
                    conn.setRequestProperty("Content-Type", type != null ? type : "audio/mpeg");
                    try (OutputStream out = conn.getOutputStream()) { out.write(bos.toByteArray()); }
                    int code = conn.getResponseCode();
                    ok = code >= 200 && code < 300;
                    if (!ok) msg = "HTTP " + code;
                } catch (Exception e) { msg = String.valueOf(e.getMessage()); }
                final boolean fok = ok; final String fmsg = JSONObject.quote(msg);
                runOnUiThread(() -> web.evaluateJavascript(
                        "window.onNativeUploaded && window.onNativeUploaded(" + fok + "," + fmsg + ")", null));
            }).start();
        }
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        if (req == REQ_AUDIO) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) sendSongsToWeb();
            else runOnUiThread(() -> web.evaluateJavascript("window.onNativeSongs && window.onNativeSongs('[]')", null));
        }
    }

    @Override protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_FILE && fileCallback != null) {
            Uri[] uris = null;
            if (result == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    uris = new Uri[data.getClipData().getItemCount()];
                    for (int i = 0; i < uris.length; i++) uris[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) uris = new Uri[]{data.getData()};
            }
            fileCallback.onReceiveValue(uris);
            fileCallback = null;
        }
    }

    private final BroadcastReceiver controlReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String action = i.getStringExtra("action");
            if (action != null && web != null) runOnUiThread(() -> web.evaluateJavascript(
                    "window.onNativeControl && window.onNativeControl(" + JSONObject.quote(action) + ")", null));
        }
    };

    /** Hardware volume buttons: change this phone, then tell the room so every phone matches. */
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    keyCode == KeyEvent.KEYCODE_VOLUME_UP ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            float frac = max > 0 ? (float) am.getStreamVolume(AudioManager.STREAM_MUSIC) / max : 1f;
            if (web != null) web.evaluateJavascript(
                    "window.onNativeVolume && window.onNativeVolume(" + frac + ")", null);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // Background / screen off: do NOT pause the WebView. PlaybackService (foreground
    // + wake lock) keeps audio and sync alive while the screen is off.
    @Override protected void onPause() { super.onPause(); }
    @Override protected void onDestroy() {
        try { unregisterReceiver(controlReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        // Room -> Home inside the page first; only exit the app from Home.
        if (web == null) { super.onBackPressed(); return; }
        web.evaluateJavascript("window.handleNativeBack ? window.handleNativeBack() : false", value -> {
            if (!"true".equals(value)) {
                if (web.canGoBack()) web.goBack();
                else MainActivity.super.onBackPressed();
            }
        });
    }
}
