package com.enderx.quizes;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** The rules of one game. Follows app.py, so the same web pages work with both servers. */
final class Game {
    private static final int COUNTDOWN = 3;             // seconds before each question
    private static final double LATE_GRACE = 1.5;       // waiting for answers still on their way
    private static final double MAX_LAG = 3.0;          // the most network delay accepted when scoring
    private static final double RECONNECT_GRACE = 5.0;  // waiting for a player who lost connection
    private static final int MAX_NICK = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A phone or browser connected to the game. */
    abstract static class Client {
        String token;       // set for players who joined
        boolean watching;   // set for the host's screen

        abstract boolean isHost();

        abstract void emit(String event, Object data);

        abstract void close();
    }

    /** Another game on the network: its address and PIN. */
    interface Others {
        Map<String, String> urlsByPin();
    }

    static final class Media {
        final String type;
        final byte[] bytes;

        Media(String type, byte[] bytes) {
            this.type = type;
            this.bytes = bytes;
        }
    }

    private static final class Question {
        String text;
        String type;
        List<String> options = new ArrayList<>();
        Set<Integer> correct = new LinkedHashSet<>();
        List<String> accepted = new ArrayList<>();
        double time;
        int points;
        String image;
    }

    private static final class Player {
        String name;
        int score;
        String avatar;
        Object answer;
        int gained;
        JSONObject result;
        double lostAt;
        Client client;
    }

    final String pin;
    final String title;
    final List<String> warnings = new ArrayList<>();
    final JSONObject theme;
    private final Map<String, Media> media = new HashMap<>();
    private final List<Question> questions = new ArrayList<>();
    private final Map<String, Player> players = new LinkedHashMap<>();
    private final Set<Client> clients = new LinkedHashSet<>();
    private final Others others;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private String phase = "lobby";     // lobby, countdown, question, reveal, leaderboard, podium
    private int round;                  // grows with every phase change; stops outdated timers
    private int index;
    private double started;
    private List<String> shown = new ArrayList<>();
    private String qid = "";

    Game(JSONObject quiz, JSONObject theme, Others others) throws JSONException {
        this.others = others;
        title = quiz.optString("title", "Quiz");
        pin = String.valueOf(1000 + RANDOM.nextInt(9000));
        JSONArray list = quiz.getJSONArray("questions");
        for (int i = 0; i < list.length(); i++) {
            try {
                questions.add(parse(list.getJSONObject(i)));
            } catch (JSONException | IllegalArgumentException e) {
                warnings.add("Question " + (i + 1) + " skipped: " + e.getMessage());
            }
        }
        if (questions.isEmpty()) throw new JSONException("the quiz has no valid questions");
        this.theme = prepareTheme(theme);
    }

    // ---------- Loading ----------

    static JSONObject json(Object... pairs) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) {
                o.put((String) pairs[i], pairs[i + 1] == null ? JSONObject.NULL : pairs[i + 1]);
            }
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return o;
    }

    static String randomId(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static double now() {
        return System.nanoTime() / 1e9;
    }

    private static List<String> strings(JSONArray array) {
        List<String> out = new ArrayList<>();
        for (int i = 0; array != null && i < array.length(); i++) out.add(String.valueOf(array.opt(i)));
        return out;
    }

    private Question parse(JSONObject raw) throws JSONException {
        Question q = new Question();
        q.text = raw.getString("q");
        q.type = raw.optString("type", "single");
        q.options = strings(raw.optJSONArray("options"));
        JSONArray correct = raw.optJSONArray("correct");
        if (q.type.equals("text")) {
            q.accepted = strings(correct);
            if (q.accepted.isEmpty()) throw new IllegalArgumentException("no correct answer");
        } else if (!q.type.equals("sort")) {
            for (int i = 0; correct != null && i < correct.length(); i++) q.correct.add(correct.getInt(i));
            if (q.correct.isEmpty() || Collections.min(q.correct) < 0 || Collections.max(q.correct) >= q.options.size()) {
                throw new IllegalArgumentException("invalid correct answer");
            }
        }
        double time = raw.optDouble("time", 20);
        q.time = time > 0 ? time : 20;
        q.points = raw.optInt("points", 1000);
        // A random name: it doesn't reveal the answer and can't be guessed before the question.
        q.image = store(raw.optString("image"));
        return q;
    }

    /** Keeps a data: URL as a file and returns its address, or null. */
    private String store(String dataUrl) {
        int comma = dataUrl.indexOf(";base64,");
        if (!dataUrl.startsWith("data:") || comma < 0) return null;
        String type = dataUrl.substring(5, comma);
        if (!type.matches("(image/(jpeg|png|webp|gif)|audio/[a-z0-9.+-]+)")) return null;
        try {
            String path = "/media/" + randomId(12);
            media.put(path, new Media(type, Base64.getDecoder().decode(dataUrl.substring(comma + 8))));
            return path;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private JSONObject prepareTheme(JSONObject raw) {
        if (raw == null) return new JSONObject();
        JSONArray avatars = new JSONArray();
        for (String avatar : strings(raw.optJSONArray("avatars"))) {
            String path = store(avatar);
            if (path != null) avatars.put(path);
        }
        return json("lobby_bg", store(raw.optString("lobby")), "game_bg", store(raw.optString("game")),
                "music", store(raw.optString("music")), "avatars", avatars);
    }

    Media media(String path) {
        return media.get(path);
    }

    // ---------- Sending ----------

    private void toHost(String event, Object data) {
        for (Client c : clients) if (c.watching) c.emit(event, data);
    }

    private void toPlayers(String event, Object data) {
        for (Player p : players.values()) if (p.client != null) p.client.emit(event, data);
    }

    private JSONArray publicPlayers() {
        JSONArray out = new JSONArray();
        for (Player p : players.values()) {
            out.put(json("name", p.name, "score", p.score, "avatar", p.avatar, "online", p.client != null));
        }
        return out;
    }

    private void sendPlayers() {
        toHost("update_player_list", publicPlayers());
    }

    private void sendAnswerCount() {
        int answered = 0;
        for (Player p : players.values()) if (p.answer != null) answered++;
        toHost("answer_count", json("answered", answered, "total", players.size()));
    }

    /** The question without its correct answers, with the time that is really left. */
    private JSONObject questionData() {
        Question q = questions.get(index);
        return json("qid", qid, "index", index + 1, "total", questions.size(), "q", q.text,
                "time", Math.max(0, q.time - (now() - started)), "full_time", q.time, "type", q.type,
                "options", new JSONArray(shown), "image", q.image,
                // The host's phone is too small to be read by everyone, so players see the text too.
                "show_text", true);
    }

    private JSONObject revealData() {
        Question q = questions.get(index);
        Collection<?> correct = q.type.equals("text") ? q.accepted : q.type.equals("sort") ? q.options : q.correct;
        return json("type", q.type, "correct", new JSONArray(correct));
    }

    // ---------- Game flow ----------

    synchronized boolean isOpen() {
        return !phase.equals("podium");
    }

    private int setPhase(String next) {
        phase = next;
        return ++round;
    }

    private void later(double seconds, Runnable action) {
        int expected = round;
        if (timer.isShutdown()) return;
        timer.schedule(() -> {
            synchronized (this) {
                if (round == expected) action.run();
            }
        }, (long) (seconds * 1000), TimeUnit.MILLISECONDS);
    }

    private void beginCountdown() {
        for (Player p : players.values()) {
            p.answer = null;
            p.gained = 0;
            p.result = null;
        }
        setPhase("countdown");
        // Phones learn the image address only now and download it during the countdown.
        String image = questions.get(index).image;
        toHost("show_countdown", json("seconds", COUNTDOWN, "image", image));
        toPlayers("player_prepare", json("image", image));
        later(COUNTDOWN, this::showQuestion);
    }

    private void showQuestion() {
        Question q = questions.get(index);
        shown = new ArrayList<>(q.options);
        if (q.type.equals("sort") && new HashSet<>(shown).size() > 1) {
            while (shown.equals(q.options)) Collections.shuffle(shown, RANDOM);
        }
        qid = randomId(6);
        started = now();
        setPhase("question");
        JSONObject data = questionData();
        toHost("new_question", json("question", data));
        toPlayers("new_question", json("question", data, "answered", false));
        sendAnswerCount();
        later(0.1, this::watchAnswers);
    }

    private void watchAnswers() {
        if (everyoneAnswered() || now() - started >= questions.get(index).time + LATE_GRACE) reveal();
        else later(0.1, this::watchAnswers);
    }

    /** A disconnected player gets a moment to return; after that the game doesn't wait. */
    private boolean everyoneAnswered() {
        boolean answered = false;
        for (Player p : players.values()) {
            if (p.answer != null) answered = true;
            else if (p.client != null || now() - p.lostAt < RECONNECT_GRACE) return false;
        }
        return answered;
    }

    /** Returns {is it correct (1 or 0), how many matched, how many there were to match}. */
    private static int[] check(Question q, Object answer) {
        if (q.type.equals("text")) {
            String given = answer instanceof String ? ((String) answer).trim().toLowerCase(Locale.ROOT) : null;
            for (String a : q.accepted) {
                if (a.trim().toLowerCase(Locale.ROOT).equals(given)) return new int[]{1, 0, 0};
            }
            return new int[]{0, 0, 0};
        }
        List<String> given = answer instanceof JSONArray ? strings((JSONArray) answer)
                : Collections.singletonList(String.valueOf(answer));
        int matches = 0;
        if (q.type.equals("sort")) {
            for (int i = 0; i < Math.min(given.size(), q.options.size()); i++) {
                if (given.get(i).equals(q.options.get(i))) matches++;
            }
            return new int[]{given.equals(q.options) ? 1 : 0, matches, q.options.size()};
        }
        Set<Integer> chosen = new HashSet<>();
        try {
            for (String g : given) chosen.add(Integer.parseInt(g));
        } catch (NumberFormatException e) {
            return new int[]{0, 0, q.correct.size()};
        }
        for (int c : chosen) if (q.correct.contains(c)) matches++;
        return new int[]{chosen.equals(q.correct) ? 1 : 0, matches, q.correct.size()};
    }

    private void reveal() {
        if (!phase.equals("question")) return;
        setPhase("reveal");
        Question q = questions.get(index);
        for (Player p : players.values()) {
            int[] r = p.answer != null ? check(q, p.answer) : new int[3];
            p.score += p.gained;
            p.result = json("answered", p.answer != null, "correct", r[0] == 1, "matches", r[1],
                    "total_correct", r[2], "score_gained", p.gained, "total_score", p.score,
                    "correct_text", q.type.equals("text") ? q.accepted.get(0) : "");
            if (p.client != null) p.client.emit("answer_result", p.result);
        }
        toHost("reveal_host", revealData());
    }

    private List<Player> ranking() {
        List<Player> list = new ArrayList<>(players.values());
        list.sort((a, b) -> Integer.compare(b.score, a.score));
        return list;
    }

    private JSONObject top(int count) {
        JSONArray out = new JSONArray();
        for (Player p : ranking()) {
            if (out.length() == count) break;
            out.put(json("name", p.name, "score", p.score, "avatar", p.avatar));
        }
        return json("players", out);
    }

    private void showPodium() {
        setPhase("podium");
        toHost("show_podium", top(3));
        int rank = 1;
        for (Player p : ranking()) {
            if (p.client != null) p.client.emit("player_podium_info", json("rank", rank, "score", p.score));
            rank++;
        }
    }

    // ---------- Messages ----------

    /** Handles a message; what it returns is sent back as a receipt, if one was asked for. */
    synchronized Object receive(Client from, String event, Object data) {
        JSONObject body = data instanceof JSONObject ? (JSONObject) data : new JSONObject();
        switch (event) {
            case "player_join": join(from, body); break;
            case "set_avatar": setAvatar(from, body.optString("avatar_url")); break;
            case "submit_answer": return answer(from, body);
            case "host_join":
            case "start_game":
            case "reveal_request":
            case "leaderboard_request":
            case "next_question_from_leaderboard":
                if (from.isHost()) command(from, event);
                else from.close();
                break;
            default: break;
        }
        return null;
    }

    private void command(Client from, String event) {
        switch (event) {
            case "host_join":
                from.watching = true;
                clients.add(from);
                resumeHost(from);
                break;
            case "start_game":
                if (phase.equals("lobby")) beginCountdown();
                break;
            case "reveal_request":
                reveal();
                break;
            case "leaderboard_request":
                if (!phase.equals("reveal")) break;
                if (index + 1 >= questions.size()) {
                    showPodium();
                } else {
                    setPhase("leaderboard");
                    toHost("show_leaderboard", top(5));
                }
                break;
            default:
                if (!phase.equals("leaderboard")) break;
                index++;
                beginCountdown();
        }
    }

    /** After a page refresh the host returns to the same point in the game. */
    private void resumeHost(Client host) {
        host.emit("update_player_list", publicPlayers());
        switch (phase) {
            case "countdown":
                host.emit("show_countdown", json("seconds", COUNTDOWN, "image", questions.get(index).image));
                break;
            case "question":
            case "reveal":
                host.emit("new_question", json("question", questionData()));
                sendAnswerCount();
                if (phase.equals("reveal")) host.emit("reveal_host", revealData());
                break;
            case "leaderboard": host.emit("show_leaderboard", top(5)); break;
            case "podium": host.emit("show_podium", top(3)); break;
            default: break;
        }
    }

    private static void error(Client to, String text) {
        to.emit("error_msg", json("msg", text));
    }

    private void join(Client from, JSONObject data) {
        String given = data.optString("pin").trim();
        String nick = data.optString("nickname").trim().replaceAll("\\s+", " ");
        if (nick.length() > MAX_NICK) nick = nick.substring(0, MAX_NICK);
        String token = data.optString("token");
        Map<String, String> elsewhere = others.urlsByPin();
        if (given.isEmpty() && !elsewhere.isEmpty()) {
            error(from, "Enter the PIN");
            return;
        }
        if (!given.isEmpty() && !given.equals(pin)) {
            String url = elsewhere.get(given);
            if (url != null) from.emit("other_game", json("url", url, "pin", given));
            else error(from, "Wrong PIN");
            return;
        }
        if (nick.isEmpty() || token.length() < 16 || token.length() > 64) {
            error(from, "Enter a nickname");
            return;
        }
        for (Map.Entry<String, Player> entry : new ArrayList<>(players.entrySet())) {
            Player other = entry.getValue();
            if (entry.getKey().equals(token) || !other.name.equalsIgnoreCase(nick)) continue;
            if (other.client != null || players.containsKey(token)) {
                error(from, "This nickname is already taken");
                return;
            }
            // The same person is back, e.g. in another browser, and the old connection is gone.
            players.remove(entry.getKey());
            players.put(token, other);
        }
        Player player = players.get(token);
        boolean restored = player != null;
        if (!restored) {
            player = new Player();
            JSONArray avatars = theme.optJSONArray("avatars");
            player.avatar = avatars == null || avatars.length() == 0 ? null : avatars.optString(0);
            players.put(token, player);
        } else if (player.client != null && player.client != from) {
            player.client.token = null;
        }
        // One connection plays as one person.
        if (from.token != null && !from.token.equals(token)) lost(from);
        player.name = nick;
        player.client = from;
        from.token = token;
        clients.add(from);
        from.emit("join_success", json("theme", theme, "restored", restored, "phase", phase, "pin", pin,
                "name", nick, "avatar", player.avatar));
        sendPlayers();
        switch (phase) {
            case "countdown":
                from.emit("player_prepare", json("image", questions.get(index).image));
                break;
            case "question":
                from.emit("new_question", json("question", questionData(), "answered", player.answer != null));
                sendAnswerCount();
                break;
            case "reveal":
                if (player.result != null) from.emit("answer_result", player.result);
                break;
            case "podium":
                from.emit("player_podium_info", json("rank", ranking().indexOf(player) + 1, "score", player.score));
                break;
            default: break;
        }
    }

    private Player playerOf(Client client) {
        return client.token == null ? null : players.get(client.token);
    }

    private void lost(Client client) {
        Player player = playerOf(client);
        client.token = null;
        if (player == null || player.client != client) return;
        player.client = null;
        player.lostAt = now();
        sendPlayers();
    }

    synchronized void disconnected(Client client) {
        clients.remove(client);
        lost(client);
    }

    private void setAvatar(Client from, String avatar) {
        Player player = playerOf(from);
        if (player == null || !strings(theme.optJSONArray("avatars")).contains(avatar)) return;
        player.avatar = avatar;
        sendPlayers();
    }

    /** Without this receipt the phone sends the answer again. */
    private JSONObject answer(Client from, JSONObject data) {
        Player player = playerOf(from);
        if (player == null) return json("ok", false, "reason", "join");
        if (!phase.equals("question") || !qid.equals(data.optString("qid"))) return json("ok", false, "reason", "late");
        if (player.answer != null) return json("ok", true);
        if (data.isNull("answer")) return json("ok", false, "reason", "bad");

        Question q = questions.get(index);
        // The phone's own time counts, but only within a plausible network delay.
        double serverTime = now() - started;
        double phoneTime = data.optDouble("elapsed_ms", Double.NaN) / 1000;
        if (!(phoneTime >= 0)) phoneTime = serverTime;
        double elapsed = Math.max(Math.max(phoneTime, serverTime - MAX_LAG), 0);
        elapsed = Math.min(Math.min(elapsed, serverTime), q.time);

        player.answer = data.opt("answer");
        if (check(q, player.answer)[0] == 1) player.gained = (int) (q.points * (1.5 - elapsed / q.time));
        sendAnswerCount();
        return json("ok", true);
    }

    synchronized void close() {
        round++;
        timer.shutdownNow();
        toPlayers("game_closed", null);
    }
}
