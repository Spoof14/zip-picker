package io.github.spoof14.zippicker;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.function.BooleanSupplier;

/** Answers requests from the page in assets/index.html. Shared by the Android and desktop apps. */
class Api {
    private final Picker picker;
    /** Whether files can go anywhere, or only inside Downloads, as on Android. */
    private final boolean anyFolder;
    /** Tells whether mobile data is in use, or null where that doesn't apply. */
    private final BooleanSupplier metered;
    /** This app's version, such as 1.0.12, or empty if unknown. */
    private final String version;

    Api(Picker picker, boolean anyFolder, BooleanSupplier metered, String version) {
        this.picker = picker;
        this.anyFolder = anyFolder;
        this.metered = metered;
        this.version = version;
    }

    /** Does what the page asked for, and returns the answer as JSON. */
    String handle(String action, String body) throws Exception {
        return String.valueOf(answer(action, new JSONObject(body)));
    }

    static String error(Exception e) {
        return JSONObject.quote(e instanceof PickerException
                ? e.getMessage() : "Couldn't do that: " + e.getMessage());
    }

    private Object answer(String action, JSONObject body) throws Exception {
        switch (action) {
            case "open":
                picker.open(body.getString("url"));
                return describe();
            case "state":
                return picker.entries() == null ? null : describe();
            case "update":
                return update();
            case "folder":
                return new JSONObject().put("path", describe(folder(body.optString("folder"))))
                        .put("any", anyFolder).put("wifi", metered != null);
            case "download":
                JSONArray a = body.getJSONArray("ids");
                List<Integer> ids = new ArrayList<>();
                for (int i = 0; i < a.length(); i++) ids.add(a.getInt(i));
                Picker.Options o = new Picker.Options();
                o.connections = body.getInt("connections");
                o.folder = folder(body.optString("folder"));
                o.flat = body.optBoolean("flat");
                o.wifiOnly = metered != null && body.optBoolean("wifiOnly");
                o.speedLimit = body.optLong("speedLimit");
                picker.start(ids, o, o.wifiOnly && metered.getAsBoolean());
                return null;
            case "adjust":
                Picker.Job j = picker.job();
                if (j != null && j.running) {
                    j.setConnections(body.getInt("connections"));
                    j.speedLimit = body.optLong("speedLimit");
                    j.wifiOnly = metered != null && body.optBoolean("wifiOnly");
                    j.paused = j.wifiOnly && metered.getAsBoolean();
                }
                return null;
            case "stop":
                picker.stop();
                return null;
            case "status":
                return status();
            default:
                throw new IllegalArgumentException(action);
        }
    }

    /** Finds the newest release. Returns its version if it's newer than this one, or else null. */
    private String update() {
        if (version.isEmpty()) return null;
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(
                    "https://api.github.com/repos/Spoof14/zip-picker/releases/latest").openConnection();
            c.setConnectTimeout(10_000);
            c.setReadTimeout(10_000);
            c.setRequestProperty("User-Agent", "ZipPicker/1.0");
            try (Scanner in = new Scanner(c.getInputStream(), "UTF-8").useDelimiter("\\A")) {
                String latest = new JSONObject(in.next()).getString("tag_name").replaceFirst("^v", "");
                return newer(latest, version) ? JSONObject.quote(latest) : null;
            }
        } catch (Exception e) {
            return null; // Offline, for example. It's checked again next time.
        }
    }

    static boolean newer(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.min(x.length, y.length); i++) {
            int order = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (order != 0) return order > 0;
        }
        return x.length > y.length;
    }

    /** Turns what the user typed into a folder. Plain names are inside Downloads. */
    private File folder(String typed) throws PickerException {
        String name = typed.trim();
        if (name.isEmpty()) return picker.root;
        if (anyFolder && new File(name).isAbsolute()) return new File(name);
        return Picker.safePath(picker.root.getParentFile(), name.replace('\\', '/'));
    }

    private String describe(File folder) {
        File downloads = picker.root.getParentFile();
        return anyFolder ? folder.getPath()
                : downloads.getName() + folder.getPath().substring(downloads.getPath().length());
    }

    private JSONObject describe() throws JSONException {
        JSONArray files = new JSONArray();
        for (ZipIndex.Entry e : picker.entries()) {
            files.put(new JSONObject().put("name", e.name).put("size", e.size)
                    .put("packed", e.packed).put("ok", e.supported()));
        }
        return new JSONObject().put("size", picker.zipSize())
                .put("files", files);
    }

    private JSONObject status() throws JSONException {
        Picker.Job j = picker.job();
        if (j == null) return null;
        return new JSONObject().put("running", j.running).put("stop", j.stop).put("paused", j.paused)
                .put("active", new JSONArray(j.active)).put("bytes", j.bytes.get())
                .put("received", j.received.get()).put("total", j.total)
                .put("files", j.files).put("done", j.done.get()).put("skipped", j.skipped)
                .put("errors", new JSONArray(j.errors)).put("elapsed", j.seconds());
    }
}
