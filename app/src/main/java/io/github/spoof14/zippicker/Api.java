package io.github.spoof14.zippicker;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Answers requests from the page in assets/index.html. Shared by the Android and desktop apps. */
class Api {
    private final Picker picker;
    /** Where files are saved, in words for the user. */
    private final String folder;

    Api(Picker picker, String folder) {
        this.picker = picker;
        this.folder = folder;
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
            case "download":
                JSONArray a = body.getJSONArray("ids");
                List<Integer> ids = new ArrayList<>();
                for (int i = 0; i < a.length(); i++) ids.add(a.getInt(i));
                picker.start(ids, body.getInt("connections"));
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

    private JSONObject describe() throws JSONException {
        JSONArray files = new JSONArray();
        for (ZipIndex.Entry e : picker.entries()) {
            files.put(new JSONObject().put("name", e.name).put("size", e.size)
                    .put("packed", e.packed).put("ok", e.supported()));
        }
        return new JSONObject().put("folder", folder).put("size", picker.zipSize())
                .put("files", files);
    }

    private JSONObject status() throws JSONException {
        Picker.Job j = picker.job();
        if (j == null) return null;
        return new JSONObject().put("running", j.running).put("stop", j.stop)
                .put("active", new JSONArray(j.active)).put("bytes", j.bytes.get())
                .put("received", j.received.get()).put("total", j.total)
                .put("files", j.files).put("done", j.done.get()).put("skipped", j.skipped)
                .put("errors", new JSONArray(j.errors)).put("elapsed", j.seconds());
    }
}
