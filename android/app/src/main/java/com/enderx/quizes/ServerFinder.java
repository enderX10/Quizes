package com.enderx.quizes;

import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.os.Build;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;

/** Checks whether a game server runs at an address. Call off the main thread. */
final class ServerFinder {
    private static final int[] PORTS = {5000, 80};
    private static final int DISCOVERY_PORT = 5005;
    private static final int DISCOVERY_MS = 1500;

    private ServerFinder() {}

    /** Finds a game server on the network: asks everyone first, then tries the gateway. */
    static String find(ConnectivityManager cm, Network network) {
        String url = askNetwork(cm, network);
        return url != null ? url : findAtGateway(cm, network);
    }

    /**
     * Asks the whole network which device hosts a game. Any server with an open game will do:
     * if there are several games, its page asks for a PIN and goes to the right one.
     */
    private static String askNetwork(ConnectivityManager cm, Network network) {
        LinkProperties link = cm.getLinkProperties(network);
        if (link == null) return null;
        String idle = null;     // a server where nobody has opened a game yet
        try (DatagramSocket socket = new DatagramSocket()) {
            network.bindSocket(socket);
            socket.setBroadcast(true);
            byte[] question = "{\"app\": \"quizes\", \"ask\": \"games\"}".getBytes(StandardCharsets.UTF_8);
            for (InetAddress target : targets(link)) {
                try {
                    socket.send(new DatagramPacket(question, question.length, target, DISCOVERY_PORT));
                } catch (Exception ignored) {
                    // The other addresses may still work.
                }
            }
            long end = System.nanoTime() + DISCOVERY_MS * 1_000_000L;
            byte[] buffer = new byte[1024];
            while (true) {
                int left = (int) ((end - System.nanoTime()) / 1_000_000L);
                if (left <= 0) break;
                socket.setSoTimeout(left);
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                try {
                    JSONObject answer = new JSONObject(
                            new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8));
                    String url = "http://" + packet.getAddress().getHostAddress() + ":" + answer.getInt("port");
                    if (!isGame(network, url)) continue;
                    if (!answer.optString("pin").isEmpty()) return url;
                    idle = url;
                } catch (Exception ignored) {
                    // Not an answer from a game server.
                }
            }
        } catch (SocketTimeoutException e) {
            return idle;
        } catch (Exception e) {
            return null;
        }
        return idle;
    }

    /** Broadcast addresses of the network, plus the gateway for networks that block broadcasts. */
    private static Set<InetAddress> targets(LinkProperties link) throws Exception {
        Set<InetAddress> targets = new LinkedHashSet<>();
        targets.add(InetAddress.getByName("255.255.255.255"));
        for (LinkAddress address : link.getLinkAddresses()) {
            int prefix = address.getPrefixLength();
            if (!(address.getAddress() instanceof Inet4Address) || prefix < 1 || prefix > 30) continue;
            int ip = ByteBuffer.wrap(address.getAddress().getAddress()).getInt();
            targets.add(InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(ip | (-1 >>> prefix)).array()));
        }
        for (RouteInfo route : link.getRoutes()) {
            InetAddress gateway = route.getGateway();
            if (gateway instanceof Inet4Address && !gateway.isAnyLocalAddress()) targets.add(gateway);
        }
        return targets;
    }

    /** On the Raspberry Pi's own network the Pi is the gateway, so the game is at the gateway address. */
    private static String findAtGateway(ConnectivityManager cm, Network network) {
        LinkProperties link = cm.getLinkProperties(network);
        if (link == null) return null;
        Set<String> hosts = new LinkedHashSet<>();
        for (RouteInfo route : link.getRoutes()) {
            if (route.getGateway() instanceof Inet4Address && !route.getGateway().isAnyLocalAddress()) {
                hosts.add(route.getGateway().getHostAddress());
            }
        }
        if (Build.VERSION.SDK_INT >= 30 && link.getDhcpServerAddress() != null) {
            hosts.add(link.getDhcpServerAddress().getHostAddress());
        }
        for (String host : hosts) {
            for (int port : PORTS) {
                String url = "http://" + host + ":" + port;
                if (isGame(network, url)) return url;
            }
        }
        return null;
    }

    static boolean isGame(Network network, String baseUrl) {
        return ping(network, baseUrl) != null;
    }

    /** The server's description of itself, or null if there is no game server there. */
    static JSONObject ping(Network network, String baseUrl) {
        HttpURLConnection http = null;
        try {
            URL url = new URL(baseUrl + "/ping");
            http = (HttpURLConnection) (network == null ? url.openConnection() : network.openConnection(url));
            http.setConnectTimeout(2000);
            http.setReadTimeout(2000);
            http.setInstanceFollowRedirects(false);
            if (http.getResponseCode() != 200) return null;
            try (InputStream in = http.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[512];
                int n;
                while (body.size() < 2048 && (n = in.read(buffer)) > 0) body.write(buffer, 0, n);
                JSONObject answer = new JSONObject(body.toString("UTF-8"));
                return "quizes".equals(answer.optString("app")) ? answer : null;
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (http != null) http.disconnect();
        }
    }
}
