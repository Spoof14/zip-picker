package io.github.spoof14.zippicker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Shows the bundled page in assets/index.html and answers its requests. */
public class MainActivity extends Activity {
    /** Lives as long as the app, so a download survives the screen being closed. */
    static final Picker PICKER = new Picker(new File(Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS), "ZipPicker"));

    private final ExecutorService worker = Executors.newCachedThreadPool();
    private Api api;
    WebView web;

    @Override
    @SuppressLint("SetJavaScriptEnabled") // Only the bundled page is ever loaded.
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        api = new Api(PICKER, false,
                getSystemService(ConnectivityManager.class)::isActiveNetworkMetered);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true); // Remembers the settings.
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
                    result = api.handle(action, body);
                    if (action.equals("download")) {
                        startForegroundService(new Intent(MainActivity.this, DownloadService.class));
                    }
                } catch (Exception e) {
                    ok = false;
                    result = Api.error(e);
                }
                String js = "reply(" + id + "," + ok + "," + JSONObject.quote(result) + ")";
                runOnUiThread(() -> {
                    if (!isDestroyed()) web.evaluateJavascript(js, null);
                });
            });
        }
    }
}
