package io.github.spoof14.zippicker;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Answers requests from the page in assets/index.html. Shared by the Android and desktop apps. */
class Api {
    private final Picker picker;
    /** Whether files can go anywhere, or only inside Downloads, as on Android. */
    private final boolean anyFolder;
    /** Tells whether mobile data is in use, or null where that doesn't apply. */
    private final BooleanSupplier metered;

    Api(Picker picker, boolean anyFolder, BooleanSupplier metered) {
        this.picker = picker;
        this.anyFolder = anyFolder;
        this.metered = metered;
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
                picker.start(ids, o, o.wifiOnly && metered.getAsBoolean());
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
