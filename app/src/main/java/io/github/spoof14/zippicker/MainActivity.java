package io.github.spoof14.zippicker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Shows the bundled page in assets/index.html and answers its requests. */
public class MainActivity extends Activity {
    /** Lives as long as the app, so a download survives the screen being closed. */
    static final Picker PICKER = new Picker(new File(Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS), "ZipPicker"));

    private final ExecutorService worker = Executors.newCachedThreadPool();
    WebView web;

    @Override
    @SuppressLint("SetJavaScriptEnabled") // Only the bundled page is ever loaded.
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true); // Remembers the connections setting.
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
        } else if (Build.VERSION.SDK_INT == 29) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 0);
        }
    }

    @Override
    protected void onDestroy() {
        web.destroy(); // First, so the page can't call a closed worker.
        worker.shutdown();
        super.onDestroy();
    }

    private class Bridge {
        @JavascriptInterface
        public void call(int id, String action, String body) {
            worker.execute(() -> {
                boolean ok = true;
                String result;
                try {
                    result = String.valueOf(handle(action, new JSONObject(body)));
                } catch (Exception e) {
                    ok = false;
                    result = JSONObject.quote(e instanceof PickerException
                            ? e.getMessage() : "Couldn't do that: " + e.getMessage());
                }
                String js = "reply(" + id + "," + ok + "," + JSONObject.quote(result) + ")";
                runOnUiThread(() -> {
                    if (!isDestroyed()) web.evaluateJavascript(js, null);
                });
            });
        }
    }

    private Object handle(String action, JSONObject body) throws Exception {
        switch (action) {
            case "open":
                PICKER.open(body.getString("url"));
                return describe();
            case "state":
                return PICKER.entries() == null ? null : describe();
            case "download":
                JSONArray a = body.getJSONArray("ids");
                List<Integer> ids = new ArrayList<>();
                for (int i = 0; i < a.length(); i++) ids.add(a.getInt(i));
                PICKER.start(ids, body.getInt("connections"));
                startForegroundService(new Intent(this, DownloadService.class));
                return null;
            case "stop":
                PICKER.stop();
                return null;
            case "status":
                return status();
            default:
                throw new IllegalArgumentException(action);
        }
    }

    private static JSONObject describe() throws JSONException {
        JSONArray files = new JSONArray();
        for (ZipIndex.Entry e : PICKER.entries()) {
            files.put(new JSONObject().put("name", e.name).put("size", e.size)
                    .put("packed", e.packed).put("ok", e.supported()));
        }
        return new JSONObject().put("size", PICKER.zipSize()).put("files", files);
    }

    private static JSONObject status() throws JSONException {
        Picker.Job j = PICKER.job();
        if (j == null) return null;
        return new JSONObject().put("running", j.running).put("stop", j.stop)
                .put("active", new JSONArray(j.active)).put("bytes", j.bytes.get())
                .put("received", j.received.get()).put("total", j.total)
                .put("files", j.files).put("done", j.done.get()).put("skipped", j.skipped)
                .put("errors", new JSONArray(j.errors)).put("elapsed", j.seconds());
    }
}
