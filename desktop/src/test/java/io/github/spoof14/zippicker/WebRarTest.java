package io.github.spoof14.zippicker;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Gets files out of RARs on a web server with a bad connection. */
public class WebRarTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();
    private final Map<String, byte[]> files = new HashMap<>();
    private TestServer server;
    private Picker p;

    @Before
    public void serve() throws Exception {
        for (String name : TestSeeder.RARS) files.put("/" + name, TestSeeder.read(name));
        server = new TestServer(files);
        server.cut = 50_000;
        p = new Picker(new File(tmp.getRoot(), "out"));
    }

    @After
    public void stop() throws Exception {
        server.close();
    }

    private int id(String name) {
        for (int i = 0; i < p.entries().size(); i++) if (p.entries().get(i).name.equals(name)) return i;
        throw new AssertionError(name);
    }

    private Picker.Job finish() throws InterruptedException {
        for (int i = 0; i < 600 && p.job().running; i++) Thread.sleep(50);
        assertFalse("still running: " + p.job().phase + ", " + p.job().bytes, p.job().running);
        return p.job();
    }

    private Picker.Job open(String links) throws Exception {
        // Through the page's interface, which also asks about the RAR before its files are known.
        String answer = new Api(p, true, null, "", null, null).handle("open",
                new JSONObject().put("url", links).toString());
        assertTrue(answer, new JSONObject(answer).getBoolean("unlisted"));
        p.look(0, new Picker.Options());
        return finish();
    }

    private Picker.Job download(String... names) throws Exception {
        p.start(Arrays.stream(names).map(this::id).toList(), new Picker.Options(), false);
        return finish();
    }

    private void assertSaved(String... names) throws Exception {
        assertEquals(List.of(), p.job().errors);
        try (var all = Files.walk(p.root.toPath())) {
            assertEquals(Set.of(names), all.filter(Files::isRegularFile)
                    .map(f -> p.root.toPath().relativize(f).toString().replace('\\', '/'))
                    .collect(Collectors.toCollection(TreeSet::new)));
        }
        for (String name : names) {
            assertArrayEquals(name, TestSeeder.inRar(name),
                    Files.readAllBytes(new File(p.root, name).toPath()));
        }
    }

    @Test
    public void savesOnlyTheChosenFile() throws Exception {
        assertEquals(List.of(), open(server.url("/one.rar")).errors);
        assertEquals("one.rar", p.rarName());
        assertEquals(6, p.entries().size());
        server.sent.set(0);
        Picker.Job j = download("media/2.bin", "none");
        assertEquals(2, j.done.get());
        assertEquals(j.total, j.bytes.get());
        assertTrue("sent " + server.sent, server.sent.get() < 160_000);
        assertSaved("media/2.bin", "none");
        assertEquals(2, download("media/2.bin", "none").skipped);
    }

    @Test
    public void findsTheOtherPartsOfASplitRar() throws Exception {
        for (String part : List.of("/split.part1.rar", "/split.part3.rar")) {
            assertEquals(List.of(), open(server.url(part)).errors);
            assertEquals("split.part1.rar", p.rarName());
        }
        assertEquals(3, download("docs/a.txt", "media/2.bin", "media/3.bin").done.get());
        assertSaved("docs/a.txt", "media/2.bin", "media/3.bin");
    }

    @Test
    public void takesSeveralLinks() throws Exception {
        String links = "";
        for (int i = 1; i <= 4; i++) {
            files.put("/id" + i, files.get("/split.part" + i + ".rar"));
            links += server.url("/id" + i) + " ";
        }
        assertEquals(List.of(), open(links).errors);
        assertEquals("1 file.rar", p.rarName());
        download("media/3.bin");
        assertSaved("media/3.bin");

        PickerException e = assertThrows(PickerException.class,
                () -> p.open(server.url("/one.rar") + " " + server.url("/missing"), null));
        assertTrue(e.getMessage(), e.getMessage().contains("refused"));
    }

    @Test
    public void saysWhenAPartIsMissing() throws Exception {
        files.remove("/split.part1.rar");
        PickerException e = assertThrows(PickerException.class,
                () -> p.open(server.url("/split.part2.rar"), null));
        assertTrue(e.getMessage(), e.getMessage().contains("part 1"));

        files.put("/split.part1.rar", TestSeeder.read("split.part1.rar"));
        files.remove("/split.part3.rar");
        open(server.url("/split.part1.rar"));
        assertTrue(p.entries().get(0).supported());
        assertFalse(p.entries().get(p.entries().size() - 1).supported());
    }

    @Test
    public void continuesAStoppedDownload() throws Exception {
        open(server.url("/one.rar"));
        server.cut = 1 << 20;
        server.delay = 300;
        String[] all = {"media/1.bin", "media/2.bin", "media/3.bin"};
        Picker.Options one = new Picker.Options();
        one.connections = 1;
        p.start(Arrays.stream(all).map(this::id).toList(), one, false);
        // Until the first piece, which is all of the first file, has arrived.
        for (int i = 0; i < 400 && p.job().bytes.get() < 170_000; i++) Thread.sleep(20);
        p.stop();
        finish();
        assertEquals(List.of(), p.job().errors);
        server.delay = 0;

        p = new Picker(p.root); // As after a restart.
        open(server.url("/one.rar"));
        server.sent.set(0);
        download(all);
        assertSaved(all);
        assertTrue("sent " + server.sent, server.sent.get() < 320_000);
    }

    @Test
    public void anExpiredLinkStopsWithOneError() throws Exception {
        open(server.url("/one.rar"));
        server.gone = true;
        Picker.Job j = download("media/1.bin", "media/2.bin", "media/3.bin");
        assertEquals(1, j.errors.size());
        assertTrue(j.errors.get(0), j.errors.get(0).contains("expired"));
        server.gone = false; // And a fresh one carries on.
        download("media/1.bin", "media/2.bin", "media/3.bin");
        assertSaved("media/1.bin", "media/2.bin", "media/3.bin");
    }
}
