package io.github.spoof14.zippicker;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Starts a download, presses the update button and confirms. Part of .github/emulator-test.sh, which
 * serves the files. Success ends this process, so that script checks what happened.
 */
@RunWith(AndroidJUnit4.class)
public class UpdateTest {
    private static final String SERVER = "http://127.0.0.1:9100/";
    private final StringBuilder seen = new StringBuilder();

    @Test
    public void updatesDuringADownload() throws Exception {
        UiAutomation device = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        AccessibilityServiceInfo info = device.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        device.setServiceInfo(info);
        ActivityScenario<MainActivity> app = ActivityScenario.launch(MainActivity.class);
        app.onActivity(a -> a.api.releases = SERVER + "latest.json");
        Thread.sleep(3000);
        run(app, "localStorage.clear();$('url').value='" + SERVER + "big.zip';openUrl()"
                + ".then(()=>{sel.add(0);draw();$('dl').click()})");
        for (int i = 0; i < 100; i++) {
            Picker.Job j = MainActivity.PICKER.job();
            if (j != null && j.bytes.get() > 5_000_000) break;
            Thread.sleep(200);
        }
        Picker.Job job = MainActivity.PICKER.job();
        assertTrue("downloading", job != null && job.running && job.bytes.get() > 5_000_000);
        run(app, "$('ugo').onclick()");
        for (int i = 0; i < 120; i++) {
            Thread.sleep(500);
            seen.setLength(0);
            confirm(device.getRootInActiveWindow());
        }
        fail("The app is still running, so it wasn't updated. On the screen: " + seen);
    }

    /** Presses Update or Install, depending on the Android version, in Android's own dialog. */
    private void confirm(AccessibilityNodeInfo node) {
        if (node == null) return;
        String text = String.valueOf(node.getText());
        seen.append(node.getPackageName()).append(' ').append(node.getViewIdResourceName())
                .append(" \"").append(text).append("\" enabled=").append(node.isEnabled()).append("; ");
        if (String.valueOf(node.getPackageName()).contains("packageinstaller")
                && node.isClickable() && text.matches("(?i)update|install|update anyway")) {
            seen.append("pressed=")
                    .append(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)).append("; ");
        }
        for (int i = 0; i < node.getChildCount(); i++) confirm(node.getChild(i));
    }

    private static void run(ActivityScenario<MainActivity> app, String js) {
        app.onActivity(a -> a.web.evaluateJavascript(js, null));
    }
}
