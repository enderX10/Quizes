package com.enderx.quizes;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The game server on the phone: a small web server that also speaks Socket.IO (WebSocket only)
 * and answers phones looking for games on the network.
 */
final class GameServer {
    /** Reads the web pages bundled with the app. */
    interface Assets {
        InputStream open(String name) throws IOException;
    }

    private static final int FIRST_PORT = 5000;
    private static final int DISCOVERY_PORT = 5005;
    private static final int MAX_CONNECTIONS = 300;
    private static final int MAX_MESSAGE = 64 * 1024;
    private static final int PING_MS = 10_000;
    private static final Set<String> STATIC = new HashSet<>(java.util.Arrays.asList("lang.js", "icon.svg", "icon-180.png",
            "lib/socket.io-4.7.2.min.js", "lib/sortable-1.15.0.min.js", "lib/confetti-1.6.0.min.js"));

    private final Assets assets;
    private final Game game;
    private final String language;     // texts in the language chosen by the host, as JSON
    private final String id = Game.randomId(8);
    private final String hostKey = Game.randomId(18);
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicInteger connections = new AtomicInteger();
    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final ServerSocket server;
    private DatagramSocket discovery;
    private volatile boolean closed;

    private static final class Peer {
        final String url;
        final String pin;
        final long seen = System.nanoTime();

        Peer(String url, String pin) {
            this.url = url;
            this.pin = pin;
        }

        long age() {
            return (System.nanoTime() - seen) / 1_000_000_000L;
        }
    }

    GameServer(Assets assets, JSONObject quiz, JSONObject theme, JSONObject texts) throws IOException, JSONException {
        this.assets = assets;
        game = new Game(quiz, theme, this::otherGames);
        language = Game.json("id", id, "texts", texts).toString();
        server = bind();
        run("accept", this::accept);
        run("discovery", this::answerDiscovery);
        run("peers", this::lookForOthers);
    }

    private static ServerSocket bind() throws IOException {
        IOException problem = null;
        for (int port = FIRST_PORT; port < FIRST_PORT + 5; port++) {
            ServerSocket s = new ServerSocket();
            try {
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(port), 100);
                return s;
            } catch (IOException e) {
                s.close();
                problem = e;
            }
        }
        throw problem;
    }

    private static void run(String name, Runnable task) {
        Thread t = new Thread(task, "quizes-" + name);
        t.setDaemon(true);
        t.start();
    }

    /** The host's page; the key in it lets only this phone control the game. */
    String hostUrl() {
        return "http://127.0.0.1:" + server.getLocalPort() + "/host?key=" + hostKey;
    }

    void close() {
        game.close();
        // Let the goodbye message reach the players first.
        run("close", () -> {
            sleep(300);
            closed = true;
            closeQuietly(server);
            if (discovery != null) discovery.close();
            for (Socket s : sockets) closeQuietly(s);
        });
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // Nothing more to do.
        }
    }

    // ---------- Network addresses ----------

    /** This phone's address on Wi-Fi or on its own hotspot, or null. */
    static InterfaceAddress localAddress() {
        InterfaceAddress best = null;
        int bestRank = 0;
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                int rank = rank(n.getName());
                if (rank <= bestRank || !n.isUp()) continue;
                for (InterfaceAddress a : n.getInterfaceAddresses()) {
                    if (a.getAddress() instanceof Inet4Address && a.getAddress().isSiteLocalAddress()) {
                        best = a;
                        bestRank = rank;
                    }
                }
            }
        } catch (IOException | NullPointerException e) {
            return null;
        }
        return best;
    }

    /** Players can't reach the phone through mobile data or a VPN. A hotspot beats ordinary Wi-Fi. */
    private static int rank(String name) {
        if (name.matches("(ap|swlan|softap|wlan1|wifi_br|br).*")) return 3;
        if (name.matches("(wlan|wifi).*")) return 2;
        return name.matches("(eth|usb|rndis).*") ? 1 : 0;
    }

    private String publicUrl() {
        InterfaceAddress a = localAddress();
        return "http://" + (a == null ? "127.0.0.1" : a.getAddress().getHostAddress()) + ":" + server.getLocalPort();
    }

    // ---------- Finding games on the network ----------

    private Map<String, String> otherGames() {
        Map<String, String> found = new HashMap<>();
        for (Peer p : peers.values()) if (!p.pin.isEmpty() && p.age() < 10) found.put(p.pin, p.url);
        return found;
    }

    private void answerDiscovery() {
        try (DatagramSocket s = new DatagramSocket(null)) {
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(DISCOVERY_PORT));
            discovery = s;
            byte[] buffer = new byte[512];
            while (!closed) {
                DatagramPacket p = new DatagramPacket(buffer, buffer.length);
                s.receive(p);
                try {
                    JSONObject ask = new JSONObject(new String(buffer, 0, p.getLength(), StandardCharsets.UTF_8));
                    if (!"quizes".equals(ask.optString("app")) || !"games".equals(ask.optString("ask"))) continue;
                    String title = game.title.length() > 80 ? game.title.substring(0, 80) : game.title;
                    byte[] answer = Game.json("app", "quizes", "id", id, "port", server.getLocalPort(), "title", title,
                            "pin", game.isOpen() ? game.pin : "").toString().getBytes(StandardCharsets.UTF_8);
                    s.send(new DatagramPacket(answer, answer.length, p.getSocketAddress()));
                } catch (JSONException | IOException ignored) {
                    // Someone else's message, or they are gone.
                }
            }
        } catch (IOException ignored) {
            // The game still works through its address and QR code.
        }
    }

    private void lookForOthers() {
        byte[] question = "{\"app\": \"quizes\", \"ask\": \"games\"}".getBytes(StandardCharsets.UTF_8);
        while (!closed) {
            try (DatagramSocket s = new DatagramSocket()) {
                s.setBroadcast(true);
                s.setSoTimeout(1000);
                Set<InetAddress> targets = new LinkedHashSet<>();
                targets.add(InetAddress.getByName("255.255.255.255"));
                InterfaceAddress own = localAddress();
                if (own != null && own.getBroadcast() != null) targets.add(own.getBroadcast());
                for (InetAddress target : targets) {
                    try {
                        s.send(new DatagramPacket(question, question.length, target, DISCOVERY_PORT));
                    } catch (IOException ignored) {
                        // The other address may still work.
                    }
                }
                byte[] buffer = new byte[1024];
                while (true) {
                    DatagramPacket p = new DatagramPacket(buffer, buffer.length);
                    s.receive(p);
                    try {
                        JSONObject a = new JSONObject(new String(buffer, 0, p.getLength(), StandardCharsets.UTF_8));
                        String pin = a.getString("pin");
                        if (!"quizes".equals(a.optString("app")) || id.equals(a.getString("id")) || !pin.matches("\\d*")) continue;
                        peers.put(a.getString("id"), new Peer(
                                "http://" + p.getAddress().getHostAddress() + ":" + a.getInt("port"), pin));
                    } catch (JSONException ignored) {
                        // Not a game server.
                    }
                }
            } catch (IOException ignored) {
                // Nobody else has answered.
            }
            peers.values().removeIf(p -> p.age() > 60);
            sleep(2000);
        }
    }

    // ---------- Web server ----------

    private void accept() {
        while (!closed) {
            try {
                Socket s = server.accept();
                if (connections.incrementAndGet() > MAX_CONNECTIONS) {
                    connections.decrementAndGet();
                    s.close();
                    continue;
                }
                sockets.add(s);
                run("client", () -> {
                    try {
                        s.setTcpNoDelay(true);
                        s.setSoTimeout(10_000);
                        serve(s);
                    } catch (IOException | RuntimeException ignored) {
                        // The connection broke or sent nonsense; the player's page reconnects by itself.
                    } finally {
                        sockets.remove(s);
                        connections.decrementAndGet();
                        closeQuietly(s);
                    }
                });
            } catch (IOException e) {
                if (!closed) sleep(100);
            }
        }
    }

    private static String readLine(InputStream in, int[] left) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int b; (b = in.read()) != '\n'; ) {
            if (b < 0) throw new EOFException();
            if (--left[0] < 0) throw new IOException("request too long");
            if (b != '\r') line.write(b);
        }
        return line.toString("UTF-8");
    }

    private void serve(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 16 * 1024);
        int[] left = {16 * 1024};
        String[] request = readLine(in, left).split(" ");
        Map<String, String> headers = new HashMap<>();
        for (String line; !(line = readLine(in, left)).isEmpty(); ) {
            int colon = line.indexOf(':');
            if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
        }
        if (request.length != 3 || !(request[0].equals("GET") || request[0].equals("HEAD"))) {
            reply(out, "405 Method Not Allowed", "text/plain", "", new byte[0], true);
            return;
        }
        String[] target = request[1].split("\\?", 2);
        String path = URLDecoder.decode(target[0], "UTF-8");
        String query = target.length > 1 ? target[1] : "";
        boolean body = request[0].equals("GET");
        boolean host = isHost(headers, query);

        if (path.equals("/socket.io/")) {
            if ("websocket".equalsIgnoreCase(headers.get("upgrade")) && headers.containsKey("sec-websocket-key")) {
                new Connection(socket, in, out, host).run(headers.get("sec-websocket-key"));
            } else {
                reply(out, "400 Bad Request", "application/json", "", utf8("{\"code\":0,\"message\":\"Transport unknown\"}"), body);
            }
        } else if (path.equals("/")) {
            reply(out, "200 OK", "text/html; charset=utf-8", "", utf8(playerPage()), body);
        } else if (path.equals("/host") && host) {
            reply(out, "200 OK", "text/html; charset=utf-8",
                    "Set-Cookie: host=" + hostKey + "; Path=/; HttpOnly; SameSite=Strict\r\n", utf8(hostPage()), body);
        } else if (path.equals("/language.js")) {
            reply(out, "200 OK", "text/javascript; charset=utf-8", "Cache-Control: no-store\r\n",
                    utf8("window.LANGUAGE = " + language + ";"), body);
        } else if (path.equals("/ping")) {
            reply(out, "200 OK", "application/json", "", utf8(Game.json(
                    "app", "quizes", "version", 2, "wifi_name", "", "bssid", "").toString()), body);
        } else if (path.equals("/games")) {
            Map<String, String> others = otherGames();
            boolean here = game.isOpen();
            reply(out, "200 OK", "application/json", "Cache-Control: no-store\r\n", utf8(Game.json(
                    "here", here, "title", here ? game.title : "", "language", id, "count", others.size() + (here ? 1 : 0),
                    "other", others.size() == 1 && !here ? others.values().iterator().next() : null).toString()), body);
        } else if (path.startsWith("/static/") && STATIC.contains(path.substring(8))) {
            String type = path.endsWith(".js") ? "text/javascript" : path.endsWith(".svg") ? "image/svg+xml" : "image/png";
            reply(out, "200 OK", type, "Cache-Control: max-age=86400\r\n", asset(path.substring(8)), body);
        } else if (game.media(path) != null) {
            sendMedia(out, game.media(path), headers.get("range"), body);
        } else {
            reply(out, "404 Not Found", "text/plain", "", utf8("Not found"), body);
        }
    }

    private boolean isHost(Map<String, String> headers, String query) {
        String cookies = "; " + headers.getOrDefault("cookie", "") + ";";
        return ("&" + query + "&").contains("&key=" + hostKey + "&") || cookies.contains("; host=" + hostKey + ";");
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void reply(OutputStream out, String status, String type, String extra, byte[] body, boolean send)
            throws IOException {
        out.write(utf8("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n" + extra + "\r\n"));
        if (send) out.write(body);
        out.flush();
    }

    /** Music players ask for parts of the file. */
    private static void sendMedia(OutputStream out, Game.Media m, String range, boolean send) throws IOException {
        String extra = "Accept-Ranges: bytes\r\nCache-Control: private, max-age=3600\r\n";
        Matcher r = Pattern.compile("bytes=(\\d{1,9})-(\\d{1,9})?").matcher(range == null ? "" : range);
        if (!r.matches() || Integer.parseInt(r.group(1)) >= m.bytes.length) {
            reply(out, "200 OK", m.type, extra, m.bytes, send);
            return;
        }
        int from = Integer.parseInt(r.group(1));
        int to = r.group(2) == null ? m.bytes.length - 1 : Math.min(Integer.parseInt(r.group(2)), m.bytes.length - 1);
        byte[] part = java.util.Arrays.copyOfRange(m.bytes, from, Math.max(from, to) + 1);
        reply(out, "206 Partial Content", m.type,
                extra + "Content-Range: bytes " + from + "-" + Math.max(from, to) + "/" + m.bytes.length + "\r\n", part, send);
    }

    // ---------- Pages ----------

    private byte[] asset(String name) throws IOException {
        try (InputStream in = assets.open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
            return out.toByteArray();
        }
    }

    /** The pages are shared with app.py, but this server supports only WebSocket. */
    private String page(String name, String connect, String websocketOnly) throws IOException {
        String text = new String(asset(name), StandardCharsets.UTF_8);
        if (!text.contains(connect)) throw new IOException(name + " has changed");
        return text.replace(connect, websocketOnly);
    }

    private String playerPage() throws IOException {
        return page("index.html", "io({", "io({transports: ['websocket'], ");
    }

    private static String esc(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&#34;").replace("'", "&#39;");
    }

    private String hostPage() throws IOException {
        String text = page("host.html", "io()", "io({transports: ['websocket']})");
        Map<String, String> values = new HashMap<>();
        String url = publicUrl();
        values.put("title", esc(game.title));
        values.put("pin", game.pin);
        values.put("url", esc(url));
        values.put("url_qr|safe", QrCode.svg(url + "/?pin=" + game.pin));
        values.put("hint", "Players: join the same Wi-Fi as this phone, then open the Quizes app or scan the code.");
        for (String key : new String[]{"lobby_bg", "game_bg", "music"}) {
            if (!game.theme.isNull(key)) values.put("theme." + key, game.theme.optString(key));
        }
        StringBuilder warnings = new StringBuilder();
        for (String w : game.warnings) warnings.append("<div class=\"warnings\">").append(esc(w)).append("</div>");
        text = replaceAll(text, "\\{% for w in warnings %\\}.*?\\{% endfor %\\}", m -> warnings.toString());
        text = replaceAll(text, "\\{% if ([\\w.]+) %\\}(.*?)\\{% endif %\\}", m -> values.containsKey(m.group(1)) ? m.group(2) : "");
        return replaceAll(text, "\\{\\{ ([\\w.|]+) \\}\\}", m -> values.getOrDefault(m.group(1), ""));
    }

    private interface Replacement {
        String of(Matcher m);
    }

    private static String replaceAll(String text, String pattern, Replacement by) {
        Matcher m = Pattern.compile(pattern, Pattern.DOTALL).matcher(text);
        StringBuffer out = new StringBuffer();
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(by.of(m)));
        return m.appendTail(out).toString();
    }

    // ---------- Socket.IO over WebSocket ----------

    private final class Connection extends Game.Client {
        private final Socket socket;
        private final DataInputStream in;
        private final OutputStream out;
        private final boolean host;
        private final BlockingQueue<String> outgoing = new ArrayBlockingQueue<>(256);

        Connection(Socket socket, DataInputStream in, OutputStream out, boolean host) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.host = host;
        }

        @Override
        boolean isHost() {
            return host;
        }

        @Override
        void emit(String event, Object data) {
            JSONArray message = new JSONArray().put(event);
            if (data != null) message.put(data);
            send("42" + message);
        }

        @Override
        void close() {
            closeQuietly(socket);
        }

        private void send(String text) {
            if (!outgoing.offer(text)) close();     // it hasn't read anything for a long time
        }

        void run(String key) throws IOException {
            String accept;
            try {
                accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest(utf8(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")));
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
            out.write(utf8("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n"));
            out.flush();
            socket.setSoTimeout(2 * PING_MS + 2000);
            send("0" + Game.json("sid", Game.randomId(12), "upgrades", new JSONArray(), "pingInterval", PING_MS,
                    "pingTimeout", PING_MS, "maxPayload", MAX_MESSAGE));
            GameServer.run("writer", this::write);
            try {
                for (String text; (text = readMessage()) != null; ) handle(text);
            } catch (JSONException ignored) {
                // Not a Socket.IO client.
            } finally {
                game.disconnected(this);
                close();
            }
        }

        /** The only thread that writes, so a slow phone never holds up the game. */
        private void write() {
            long nextPing = System.nanoTime() + PING_MS * 1_000_000L;
            try {
                while (!socket.isClosed()) {
                    long wait = nextPing - System.nanoTime();
                    String text = wait <= 0 ? null : outgoing.poll(wait, TimeUnit.NANOSECONDS);
                    if (text == null) {
                        text = "2";
                        nextPing = System.nanoTime() + PING_MS * 1_000_000L;
                    }
                    writeFrame(1, utf8(text));
                }
            } catch (IOException e) {
                close();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void writeFrame(int type, byte[] data) throws IOException {
            synchronized (out) {
                out.write(0x80 | type);
                if (data.length < 126) {
                    out.write(data.length);
                } else if (data.length < 65536) {
                    out.write(126);
                    out.write(data.length >> 8);
                    out.write(data.length);
                } else {
                    out.write(127);
                    for (int shift = 56; shift >= 0; shift -= 8) out.write((int) ((long) data.length >> shift));
                }
                out.write(data);
                out.flush();
            }
        }

        /** The next text message, or null when the other side leaves. */
        private String readMessage() throws IOException {
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            while (true) {
                int first;
                try {
                    first = in.read();
                } catch (SocketTimeoutException e) {
                    return null;    // no answer to our pings
                }
                if (first < 0) return null;
                int second = in.readUnsignedByte();
                long length = second & 127;
                if (length == 126) length = in.readUnsignedShort();
                else if (length == 127) length = in.readLong();
                if ((second & 128) == 0 || length < 0 || length + message.size() > MAX_MESSAGE) {
                    throw new IOException("bad frame");
                }
                byte[] mask = new byte[4];
                in.readFully(mask);
                byte[] data = new byte[(int) length];
                in.readFully(data);
                for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
                int type = first & 15;
                if (type == 8) return null;
                if (type == 9) writeFrame(10, data);
                if (type > 2) continue;
                message.write(data);
                if ((first & 128) != 0) return message.toString("UTF-8");
            }
        }

        private void handle(String text) throws JSONException {
            if (text.startsWith("40")) {
                send("40" + Game.json("sid", Game.randomId(12)));
            } else if (text.startsWith("42")) {
                int start = text.indexOf('[');
                if (start < 0) return;
                JSONArray message = new JSONArray(text.substring(start));
                Object receipt = game.receive(this, message.getString(0), message.opt(1));
                if (start > 2) send("43" + text.substring(2, start) + new JSONArray().put(receipt == null ? JSONObject.NULL : receipt));
            } else if (text.startsWith("41") || text.equals("1")) {
                close();
            }
        }
    }
}
