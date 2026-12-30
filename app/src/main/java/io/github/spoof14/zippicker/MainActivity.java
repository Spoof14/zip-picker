package io.github.spoof14.zippicker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shows the bundled page in assets/index.html and answers its requests. */
public class MainActivity extends Activity {
    /** Lives as long as the app, so a download survives the screen being closed. */
    static final Picker PICKER = new Picker(new File(Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS), "ZipPicker"));

    private final ExecutorService worker = Executors.newCachedThreadPool();
    private final AtomicReference<String> shared = new AtomicReference<>();
    private static final int CHOOSE_FILE = 1;
    /** Waits for the file that the user is choosing. */
    private ValueCallback<Uri[]> chosenFile;
    Api api;
    WebView web;

    @Override
    @SuppressLint("SetJavaScriptEnabled") // Only the bundled page is ever loaded.
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        api = new Api(PICKER, false,
                getSystemService(ConnectivityManager.class)::isActiveNetworkMetered, version(),
                new UpdateInstaller.Starter(this), new File(getFilesDir(), "state.json"));
        web = new WebView(this);
        // Old versions, such as the one Android 10 came with, can crash while they draw text with the
        // graphics chip ("Unknown mask format"). This page is simple enough to draw without it.
        if (webViewVersion() < 80) web.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true); // Has the settings from before 1.0.17.
        web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                try { // The page's only link is to the newest release.
                    startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                } catch (ActivityNotFoundException ignored) {
                    // There is no browser.
                }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (chosenFile != null) chosenFile.onReceiveValue(null);
                chosenFile = callback;
                try {
                    startActivityForResult(params.createIntent(), CHOOSE_FILE);
                    return true;
                } catch (ActivityNotFoundException e) {
                    chosenFile = null;
                    return false;
                }
            }
        });
        setContentView(web);
        takeSharedLink(getIntent());
        web.loadUrl("file:///android_asset/index.html");

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
        } else if (Build.VERSION.SDK_INT == 29) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 0);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != CHOOSE_FILE || chosenFile == null) return;
        chosenFile.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
        chosenFile = null;
    }

    private static int webViewVersion() {
        PackageInfo p = WebView.getCurrentWebViewPackage();
        Matcher m = Pattern.compile("^\\d+").matcher(p == null ? "" : p.versionName);
        return m.find() ? Integer.parseInt(m.group()) : 0;
    }

    private String version() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    /** Remembers a link opened with this app or shared from another app until the page asks for it. */
    private void takeSharedLink(Intent intent) {
        boolean old = (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        String text = Intent.ACTION_SEND.equals(intent.getAction())
                ? intent.getStringExtra(Intent.EXTRA_TEXT)
                : Intent.ACTION_VIEW.equals(intent.getAction()) ? intent.getDataString() : null;
        if (old || text == null) return;
        Matcher m = Pattern.compile("(https?://|magnet:\\?)\\S+", Pattern.CASE_INSENSITIVE).matcher(text);
        if (m.find()) shared.set(m.group());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        takeSharedLink(intent);
        web.evaluateJavascript("openShared()", null);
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
                    if (action.equals("shared")) {
                        String link = shared.getAndSet(null);
                        result = link == null ? "null" : JSONObject.quote(link);
                    } else {
                        result = api.handle(action, body);
                    }
                    if (action.equals("download") || action.equals("check")) {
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
