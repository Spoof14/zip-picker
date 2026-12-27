package io.github.spoof14.zippicker;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

import android.content.Intent;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Uses the real screen on a device: open a ZIP, tick a folder, download it. */
@RunWith(AndroidJUnit4.class)
public class AppTest {
    private ActivityScenario<MainActivity> app;

    private String js(String code) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        app.onActivity(a -> a.web.evaluateJavascript(code, result::complete));
        return result.get(20, TimeUnit.SECONDS);
    }

    private void waitFor(String condition) throws Exception {
        for (int i = 0; i < 150; i++) {
            if (js(condition).equals("true")) return;
            Thread.sleep(200);
        }
        throw new AssertionError(condition + " never became true. Page: "
                + js("document.body.innerText"));
    }

    @Test
    public void picksAndDownloadsAFolder() throws Exception {
        try (TestServer server = new TestServer(TestServer.sampleZip())) {
            app = ActivityScenario.launch(MainActivity.class);
            waitFor("typeof api=='function' && document.readyState=='complete'");
            js("localStorage.removeItem('unfinished')");
            js("$('url').value='" + server.url("/x.zip") + "';$('go').click()");
            waitFor("!!document.querySelector('[aria-label=\"Select photos\"]')");
            js("document.querySelector('[aria-label=\"Select photos\"]').click();$('dl').click()");
            waitFor("$('sum').textContent.startsWith('Finished. 2 of 2')");
        }
        File photos = new File(MainActivity.PICKER.root, "photos");
        assertTrue(photos.getPath(), photos.getPath().endsWith("Download/ZipPicker/photos"));
        assertArrayEquals(TestServer.RAW, Files.readAllBytes(new File(photos, "raw.bin").toPath()));
        assertArrayEquals(TestServer.TEXT, Files.readAllBytes(new File(photos, "notes.txt").toPath()));
        app.close();
    }

    @Test
    public void opensASharedLink() throws Exception {
        try (TestServer server = new TestServer(TestServer.sampleZip())) {
            Intent share = new Intent(ApplicationProvider.getApplicationContext(), MainActivity.class)
                    .setAction(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "My file " + server.url("/x.zip"));
            app = ActivityScenario.launch(share);
            waitFor("!!document.querySelector('[aria-label=\"Select photos\"]')"
                    + " && $('url').value.endsWith('/x.zip')");
        }
        app.close();
    }
}
