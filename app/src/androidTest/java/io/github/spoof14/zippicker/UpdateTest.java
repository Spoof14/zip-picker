package io.github.spoof14.zippicker;

import static org.junit.Assert.fail;

import android.app.UiAutomation;
import android.os.ParcelFileDescriptor;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.security.MessageDigest;

/**
 * Updates the app to /data/local/tmp/newer.apk by pressing its update button and confirming.
 * Success ends this process, so .github/emulator-test.sh checks the installed version instead.
 */
@RunWith(AndroidJUnit4.class)
public class UpdateTest {
    private final UiAutomation device =
            InstrumentationRegistry.getInstrumentation().getUiAutomation();

    @Test
    public void updatesItself() throws Exception {
        ByteArrayOutputStream apk = new ByteArrayOutputStream();
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(
                device.executeShellCommand("cat /data/local/tmp/newer.apk"))) {
            byte[] buf = new byte[65_536];
            for (int n; (n = in.read(buf)) > 0; ) apk.write(buf, 0, n);
        }
        try (TestServer server = new TestServer(apk.toByteArray())) {
            server.cut = Integer.MAX_VALUE;
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(apk.toByteArray());
            server.json = "{\"tag_name\":\"v1.0.99999\",\"assets\":[{\"name\":\"zip-picker.apk\","
                    + "\"digest\":\"" + String.format("sha256:%064x", new BigInteger(1, hash))
                    + "\",\"browser_download_url\":\"" + server.url("/newer.apk") + "\"}]}";
            ActivityScenario<MainActivity> app = ActivityScenario.launch(MainActivity.class);
            app.onActivity(a -> a.api.releases = server.url("/latest.json"));
            Thread.sleep(3000);
            app.onActivity(a -> a.web.evaluateJavascript("$('ugo').onclick()", null));
            for (int i = 0; i < 120; i++) {
                Thread.sleep(500);
                AccessibilityNodeInfo window = device.getRootInActiveWindow();
                if (window == null || !String.valueOf(window.getPackageName())
                        .contains("packageinstaller")) {
                    continue;
                }
                for (AccessibilityNodeInfo button
                        : window.findAccessibilityNodeInfosByViewId("android:id/button1")) {
                    button.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                }
            }
        }
        fail("The app is still running, so it wasn't updated.");
    }
}
