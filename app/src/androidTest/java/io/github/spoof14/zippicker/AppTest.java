package io.github.spoof14.zippicker;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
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
            js("keep('unfinished')");
            js("$('url').value='" + server.url("/x.zip") + "';$('go').click()");
            // Not just any list: the app may still show the ZIP from the previous test.
            waitFor("zipUrl=='" + server.url("/x.zip") + "'");
            js("document.querySelector('[aria-label=\"Select photos\"]').click();$('dl').click()");
            waitFor("$('sum').textContent.startsWith('Finished. 2 of 2')");
            js("$('chk').click()");
            waitFor("$('sum').textContent.startsWith('All 2 files are fine')");
            File text = new File(MainActivity.PICKER.root, "photos/notes.txt");
            byte[] damaged = TestServer.TEXT.clone();
            damaged[5] ^= 1;
            Files.write(text.toPath(), damaged);
            js("$('chk').click()");
            waitFor("$('sum').textContent.startsWith('1 of 2 files are fine, 1 damaged')");
            js("$('dl').click()");
            waitFor("$('sum').textContent.startsWith('Finished. 1 of 1')");
        }
        File photos = new File(MainActivity.PICKER.root, "photos");
        assertTrue(photos.getPath(), photos.getPath().endsWith("Download/ZipPicker/photos"));
        assertArrayEquals(TestServer.RAW, Files.readAllBytes(new File(photos, "raw.bin").toPath()));
        assertArrayEquals(TestServer.TEXT, Files.readAllBytes(new File(photos, "notes.txt").toPath()));
        app.close();
    }

    @Test
    public void downloadsPartOfATorrent() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File saved = new File(MainActivity.PICKER.root, "album");
        try (TestSeeder seeder = new TestSeeder(new File(context.getCacheDir(), "shared"), "v1")) {
            app = ActivityScenario.launch(new Intent(context, MainActivity.class)
                    .setAction(Intent.ACTION_VIEW).setData(Uri.parse(seeder.magnet)));
            waitFor("zipUrl.startsWith('magnet:') && files.length==5");
            js("document.querySelector('[aria-label=\"Select big.bin\"]').click();$('dl').click()");
            waitFor("$('sum').textContent.startsWith('Finished. 1 of 1')");
        }
        js("$('chk').click()");
        waitFor("$('sum').textContent.startsWith('The file is fine')");
        assertArrayEquals(TestSeeder.data("big.bin"),
                Files.readAllBytes(new File(saved, "big.bin").toPath()));
        assertArrayEquals(new String[]{"big.bin"}, saved.list());
        app.close();
        assertTrue(new File(saved, "big.bin").delete()); // The next run starts over.
    }

    @Test
    public void savesAFileFromInsideARar() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File root = MainActivity.PICKER.root, saved = new File(root, "media");
        try (TestSeeder seeder = TestSeeder.rars(new File(context.getCacheDir(), "shared"))) {
            app = ActivityScenario.launch(new Intent(context, MainActivity.class)
                    .setAction(Intent.ACTION_VIEW).setData(Uri.parse(seeder.magnet)));
            waitFor("zipUrl=='" + seeder.magnet + "' && files.length==5");
            js("document.querySelector('[aria-label=\"See files inside split.part1.rar\"]').click()");
            waitFor("rar.endsWith('split.part1.rar') && files.length==6 && !running");
            js("sel.add(files.findIndex(f=>f.name=='media/2.bin'));draw();$('dl').click()");
            waitFor("$('sum').textContent.startsWith('Finished. 1 of 1')");
        }
        assertArrayEquals(TestSeeder.inRar("media/2.bin"),
                Files.readAllBytes(new File(saved, "2.bin").toPath()));
        assertArrayEquals(new String[]{"2.bin"}, saved.list());
        // The parts of the RAR are gone.
        assertArrayEquals(new String[0], root.list((dir, name) -> name.endsWith(".part")));
        app.close();
        assertTrue(new File(saved, "2.bin").delete()); // The next run starts over.
    }

    @Test
    public void savesEverythingInARarOnTheWeb() throws Exception {
        Map<String, byte[]> files = new HashMap<>();
        for (String name : TestSeeder.RARS) files.put("/" + name, TestSeeder.read(name));
        File root = MainActivity.PICKER.root;
        try (TestServer server = new TestServer(files)) {
            app = ActivityScenario.launch(new Intent(ApplicationProvider.getApplicationContext(),
                    MainActivity.class).setAction(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, server.url("/split.part1.rar")));
            waitFor("web=='split.part1.rar' && !$('choice').hidden");
            js("$('call').click()");
            waitFor("$('sum').textContent.startsWith('Finished. 6 of 6')");
        }
        for (String name : TestSeeder.IN_RAR) {
            File f = new File(root, name);
            assertArrayEquals(name, TestSeeder.inRar(name), Files.readAllBytes(f.toPath()));
            assertTrue(f.delete()); // The next run starts over.
        }
        assertArrayEquals(new String[0], root.list((dir, name) -> name.endsWith(".part")));
        app.close();
    }

    @Test
    public void opensASharedLink() throws Exception {
        try (TestServer server = new TestServer(TestServer.sampleZip())) {
            Intent share = new Intent(ApplicationProvider.getApplicationContext(), MainActivity.class)
                    .setAction(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "My file " + server.url("/x.zip"));
            app = ActivityScenario.launch(share);
            waitFor("zipUrl=='" + server.url("/x.zip") + "'");
        }
        app.close();
    }
}
