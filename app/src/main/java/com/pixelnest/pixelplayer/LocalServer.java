package com.pixelnest.pixelplayer;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Random;

/** Offline Nearby host: this phone serves the player page + sync API on the hotspot LAN. */
public class LocalServer {
    public static final int PORT = 8765;
    private final Context ctx;
    private ServerSocket server;
    private volatile boolean running;
    private final Map<String, JSONObject> rooms = new HashMap<>();
    private final Map<String, byte[]> songs = new HashMap<>();
    private final Random rnd = new Random();

    public LocalServer(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    public synchronized String start() throws Exception {
        if (running) return hostIp();
        server = new ServerSocket(PORT);
        running = true;
        new Thread(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    new Thread(() -> handle(s)).start();
                } catch (Exception e) { if (!running) break; }
            }
        }).start();
        return hostIp();
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        server = null;
        synchronized (rooms) { rooms.clear(); songs.clear(); }
    }

    public static String hostIp() {
        String fallback = "192.168.43.1";
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    String ip = a.getHostAddress();
                    if (ip == null || ip.contains(":")) continue;
                    if (ip.startsWith("192.168.43.") || ip.startsWith("192.168.49.")) return ip;
                    if (ip.startsWith("192.168.") || ip.startsWith("10.")) fallback = ip;
                }
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    private String code() {
        String chars = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 8; i++) b.append(chars.charAt(rnd.nextInt(chars.length())));
        return b.toString();
    }

    private void prune(JSONObject r) {
        try {
            JSONObject m = r.getJSONObject("members");
            Iterator<String> it = m.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (System.currentTimeMillis() - m.getJSONObject(k).optLong("seen") > 25000) it.remove();
            }
        } catch (Exception ignored) {}
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(30000);
            InputStream in = sock.getInputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.ISO_8859_1));
            String line = br.readLine();
            if (line == null) return;
            String[] parts = line.split(" ");
            String method = parts[0], target = parts.length > 1 ? parts[1] : "/";
            Map<String, String> headers = new HashMap<>();
            String h;
            while ((h = br.readLine()) != null && !h.isEmpty()) {
                int i = h.indexOf(':');
                if (i > 0) headers.put(h.substring(0, i).trim().toLowerCase(), h.substring(i + 1).trim());
            }
            int len = 0;
            try { len = Integer.parseInt(headers.getOrDefault("content-length", "0")); } catch (Exception ignored) {}
            byte[] body = new byte[0];
            if (len > 0) {
                // body bytes follow headers; read raw from stream (reader may have buffered only headers here)
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                char[] cbuf = new char[8192];
                int remaining = len;
                // NOTE: binary upload goes through this path; ISO-8859-1 keeps bytes 1:1
                while (remaining > 0) {
                    int n = br.read(cbuf, 0, Math.min(cbuf.length, remaining));
                    if (n < 0) break;
                    for (int i = 0; i < n; i++) bos.write((byte) cbuf[i]);
                    remaining -= n;
                }
                body = bos.toByteArray();
            }
            route(sock.getOutputStream(), method, target, headers, body);
        } catch (Exception ignored) {}
    }

    private void send(OutputStream out, int status, String type, byte[] data, String extra) throws Exception {
        String head = "HTTP/1.1 " + status + " OK\r\nContent-Type: " + type
                + "\r\nContent-Length: " + data.length
                + "\r\nAccess-Control-Allow-Origin: *"
                + "\r\nAccess-Control-Allow-Methods: GET,POST,OPTIONS"
                + "\r\nAccess-Control-Allow-Headers: Content-Type,Range"
                + "\r\nAccept-Ranges: bytes\r\nCache-Control: no-store\r\n"
                + (extra == null ? "" : extra) + "\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(data);
        out.flush();
    }

    private void json(OutputStream out, int status, JSONObject o) throws Exception {
        o.put("serverNow", System.currentTimeMillis());
        send(out, status, "application/json", o.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    private void route(OutputStream out, String method, String target,
                       Map<String, String> headers, byte[] body) throws Exception {
        String path = target, query = "";
        int q = target.indexOf('?');
        if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }
        Map<String, String> qs = new HashMap<>();
        for (String kv : query.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) qs.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
        }
        if (method.equals("OPTIONS")) { send(out, 200, "text/plain", new byte[0], null); return; }
        if (path.equals("/logo.png") || path.equals("/icon-192.png")) {
            try (InputStream a = ctx.getAssets().open("logo.png")) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384]; int n;
                while ((n = a.read(buf)) > 0) bos.write(buf, 0, n);
                send(out, 200, "image/png", bos.toByteArray(), null);
            } catch (Exception e) { send(out, 404, "text/plain", new byte[0], null); }
            return;
        }
        if (path.equals("/") || path.equals("/index.html") || path.equals("/app.html")) {
            try (InputStream a = ctx.getAssets().open("index.html")) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384]; int n;
                while ((n = a.read(buf)) > 0) bos.write(buf, 0, n);
                send(out, 200, "text/html; charset=utf-8", bos.toByteArray(), null);
            }
            return;
        }
        String[] p = path.split("/");
        java.util.List<String> seg = new java.util.ArrayList<>();
        for (String x : p) if (!x.isEmpty()) seg.add(x);
        if (!seg.isEmpty() && (seg.get(0).equals("health") || seg.get(0).equals("time"))) {
            json(out, 200, new JSONObject().put("ok", true)); return;
        }
        if (!seg.isEmpty() && seg.get(0).equals("yt-search")) {
            json(out, 200, new JSONObject().put("results", new org.json.JSONArray())); return;
        }
        synchronized (rooms) {
            if (seg.size() == 1 && seg.get(0).equals("room") && method.equals("POST")) {
                JSONObject b = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
                String id = code();
                while (rooms.containsKey(id)) id = code();
                JSONObject r = new JSONObject();
                r.put("id", id); r.put("host", b.optString("name", "Host"));
                r.put("members", new JSONObject()); r.put("song", JSONObject.NULL);
                r.put("state", new JSONObject().put("playing", false).put("position", 0)
                        .put("startAt", JSONObject.NULL).put("seq", 0).put("volume", 1).put("volumeSeq", 0));
                if (b.has("pid")) r.getJSONObject("members").put(b.getString("pid"),
                        new JSONObject().put("name", b.optString("name", "Host")).put("ready", false)
                                .put("seen", System.currentTimeMillis()).put("host", true));
                rooms.put(id, r);
                json(out, 200, new JSONObject().put("room", r)); return;
            }
            if (seg.size() >= 2 && seg.get(0).equals("song")) {
                String id = seg.get(1).toUpperCase();
                JSONObject r = rooms.get(id);
                byte[] data = songs.get(id);
                if (r == null || data == null) { json(out, 404, new JSONObject().put("error", "no song")); return; }
                String type = r.optJSONObject("song") != null ? r.getJSONObject("song").optString("type", "audio/mpeg") : "audio/mpeg";
                String range = headers.get("range");
                if (range != null) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(range);
                    if (m.find()) {
                        int st = m.group(1).isEmpty() ? 0 : Integer.parseInt(m.group(1));
                        int en = m.group(2).isEmpty() ? data.length - 1 : Math.min(Integer.parseInt(m.group(2)), data.length - 1);
                        byte[] part = java.util.Arrays.copyOfRange(data, st, en + 1);
                        send(out, 206, type, part, "Content-Range: bytes " + st + "-" + en + "/" + data.length + "\r\n");
                        return;
                    }
                }
                send(out, 200, type, data, null); return;
            }
            if (seg.size() >= 2 && seg.get(0).equals("room")) {
                String id = seg.get(1).toUpperCase();
                JSONObject r = rooms.get(id);
                if (r == null) { json(out, 404, new JSONObject().put("error", "room not found")); return; }
                if (seg.size() == 2 && method.equals("GET")) {
                    prune(r); json(out, 200, new JSONObject().put("room", r)); return;
                }
                if (seg.size() == 3 && seg.get(2).equals("join")) {
                    JSONObject b = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    JSONObject members = r.getJSONObject("members");
                    boolean wasHost = members.has(b.getString("pid")) && members.getJSONObject(b.getString("pid")).optBoolean("host");
                    members.put(b.getString("pid"), new JSONObject().put("name", b.optString("name", "Guest"))
                            .put("ready", b.optBoolean("ready")).put("seen", System.currentTimeMillis()).put("host", wasHost));
                    prune(r); json(out, 200, new JSONObject().put("room", r)); return;
                }
                if (seg.size() == 3 && seg.get(2).equals("leave")) {
                    JSONObject b = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
                    if (b.has("pid")) r.getJSONObject("members").remove(b.getString("pid"));
                    prune(r); json(out, 200, new JSONObject().put("ok", true).put("room", r)); return;
                }
                if (seg.size() == 3 && seg.get(2).equals("cancel")) {
                    JSONObject b = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
                    JSONObject members = r.getJSONObject("members");
                    String pidv = b.optString("pid", "");
                    if (!members.has(pidv) || !members.getJSONObject(pidv).optBoolean("host")) {
                        json(out, 403, new JSONObject().put("error", "only host can cancel")); return;
                    }
                    rooms.remove(id); songs.remove(id);
                    json(out, 200, new JSONObject().put("ok", true).put("cancelled", true)); return;
                }
                if (seg.size() == 3 && seg.get(2).equals("song-set")) {
                    JSONObject b = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    JSONObject song = new JSONObject().put("kind", b.optString("kind", "url"))
                            .put("name", b.optString("name", "Song")).put("by", b.optString("by", ""));
                    if (b.has("ytId") && !b.isNull("ytId")) song.put("ytId", b.getString("ytId"));
                    if (b.has("url") && !b.isNull("url")) song.put("url", b.getString("url"));
                    if (b.has("thumb") && !b.isNull("thumb")) song.put("thumb", b.getString("thumb"));
                    r.put("song", song);
                    r.put("state", new JSONObject().put("playing", false).put("position", 0)
                            .put("startAt", JSONObject.NULL).put("seq", r.getJSONObject("state").optInt("seq") + 1)
                            .put("volume", r.getJSONObject("state").optDouble("volume", 1))
                            .put("volumeSeq", r.getJSONObject("state").optInt("volumeSeq")));
                    json(out, 200, new JSONObject().put("room", r)); return;
                }
                if (seg.size() == 3 && seg.get(2).equals("upload")) {
                    if (body.length > 24 * 1024 * 1024) { json(out, 413, new JSONObject().put("error", "max 24MB")); return; }
                    songs.put(id, body);
                    r.put("song", new JSONObject().put("kind", "upload")
                            .put("name", qs.getOrDefault("name", "Song"))
                            .put("type", headers.getOrDefault("content-type", "audio/mpeg"))
                            .put("size", body.length).put("by", qs.getOrDefault("by", "")));
                    r.put("state", new JSONObject().put("playing", false).put("position", 0)
                            .put("startAt", JSONObject.NULL).put("seq", r.getJSONObject("state").optInt("seq") + 1)
                            .put("volume", r.getJSONObject("state").optDouble("volume", 1))
                            .put("volumeSeq", r.getJSONObject("state").optInt("volumeSeq")));
                    json(out, 200, new JSONObject().put("room", r)); return;
                }
                if (seg.size() == 3 && seg.get(2).equals("control")) {
                    JSONObject b = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    JSONObject st = r.getJSONObject("state");
                    int seq = st.optInt("seq") + 1;
                    String action = b.optString("action");
                    double vol = st.optDouble("volume", 1); int vseq = st.optInt("volumeSeq");
                    if (action.equals("volume")) {
                        st.put("volume", Math.min(1, Math.max(0, b.optDouble("volume", 0))));
                        st.put("volumeSeq", vseq + 1); st.put("by", b.optString("by", ""));
                    } else if (action.equals("play")) {
                        r.put("state", new JSONObject().put("playing", true).put("position", b.optDouble("position", 0))
                                .put("startAt", System.currentTimeMillis() + 1500).put("seq", seq).put("volume", vol).put("volumeSeq", vseq).put("by", b.optString("by", "")));
                    } else if (action.equals("seek")) {
                        boolean playing = st.optBoolean("playing");
                        r.put("state", new JSONObject().put("playing", playing).put("position", b.optDouble("position", 0))
                                .put("startAt", playing ? System.currentTimeMillis() + 1500 : JSONObject.NULL).put("seq", seq).put("volume", vol).put("volumeSeq", vseq).put("by", b.optString("by", "")));
                    } else if (action.equals("pause")) {
                        double pos = st.optBoolean("playing") && !st.isNull("startAt")
                                ? st.optDouble("position", 0) + Math.max(0, (System.currentTimeMillis() - st.optLong("startAt")) / 1000.0)
                                : st.optDouble("position", 0);
                        r.put("state", new JSONObject().put("playing", false).put("position", pos)
                                .put("startAt", JSONObject.NULL).put("seq", seq).put("volume", vol).put("volumeSeq", vseq).put("by", b.optString("by", "")));
                    }
                    json(out, 200, new JSONObject().put("room", r)); return;
                }
            }
        }
        json(out, 404, new JSONObject().put("error", "not found"));
    }
}
