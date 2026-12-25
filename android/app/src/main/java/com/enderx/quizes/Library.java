package com.enderx.quizes;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/**
 * Quizzes and themes made on this phone. Each has two files: ID.json with everything,
 * and a small ID.info with its name and cover, so the gallery opens quickly.
 */
final class Library {
    private final File root;

    Library(File root) {
        this.root = root;
    }

    private File file(String kind, String id, String ending) {
        if (!kind.matches("quizzes|themes") || !id.matches("[A-Za-z0-9_-]{8,40}")) throw new IllegalArgumentException();
        return new File(new File(root, kind), id + ending);
    }

    JSONArray list(String kind) {
        File[] files = new File(root, kind).listFiles((dir, name) -> name.endsWith(".info"));
        JSONArray out = new JSONArray();
        if (files == null) return out;
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : files) {
            try {
                out.put(new JSONObject(read(f)).put("id", f.getName().replace(".info", "")));
            } catch (IOException | JSONException ignored) {
                // A damaged entry must not hide the others.
            }
        }
        return out;
    }

    String load(String kind, String id) throws IOException {
        return read(file(kind, id, ".json"));
    }

    String save(String kind, String id, String data, String info) throws IOException {
        String name = id.isEmpty() ? Game.randomId(9) : id;
        write(file(kind, name, ".json"), data);
        write(file(kind, name, ".info"), info);
        return name;
    }

    boolean delete(String kind, String id) {
        return file(kind, id, ".info").delete() & file(kind, id, ".json").delete();
    }

    /** Work in progress, kept in case Android closes the app. */
    String draft() {
        try {
            return read(new File(root, "draft.json"));
        } catch (IOException e) {
            return "";
        }
    }

    void setDraft(String text) throws IOException {
        File draft = new File(root, "draft.json");
        if (text.isEmpty()) Files.deleteIfExists(draft.toPath());
        else write(draft, text);
    }

    /** The chosen language file, or nothing for English. */
    String language() {
        try {
            return read(new File(root, "language.json"));
        } catch (IOException e) {
            return "";
        }
    }

    void setLanguage(String text) throws IOException {
        File language = new File(root, "language.json");
        if (text.isEmpty()) Files.deleteIfExists(language.toPath());
        else write(language, text);
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    /** Writes next to the old file first, so an interrupted save doesn't destroy it. */
    private static void write(File f, String text) throws IOException {
        Files.createDirectories(f.getParentFile().toPath());
        File temporary = new File(f.getPath() + ".tmp");
        Files.write(temporary.toPath(), text.getBytes(StandardCharsets.UTF_8));
        Files.move(temporary.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }
}
