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
        WebRar.space = File::getUsableSpace;
        WebRar.segmentSize = 32 << 20;
        WebRar.window = 256 << 20;
        WebRar.reserve = 1L << 30;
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
    public void isNotFooledByServersThatIgnoreTheName() throws Exception {
        files.put("/any/", files.get("/one.rar"));
        assertEquals(List.of(), open(server.url("/any/films.rar")).errors);
        assertEquals(files.get("/any/").length, p.zipSize());
        assertEquals(6, p.entries().size());
        open(server.url("/any/films.part1.rar"));
        assertEquals(files.get("/any/").length, p.zipSize());

        // The same with one part of a split RAR. The others can't be found this way.
        files.put("/any/", files.get("/split.part1.rar"));
        open(server.url("/any/films.part1.rar"));
        assertEquals(files.get("/any/").length, p.zipSize());
        files.put("/any/", files.get("/split.part2.rar"));
        PickerException e = assertThrows(PickerException.class,
                () -> p.open(server.url("/any/films.part2.rar"), null));
        assertTrue(e.getMessage(), e.getMessage().contains("part 1"));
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

    private Picker.Job everything() throws Exception {
        p.startAll(new Picker.Options(), false);
        return finish();
    }

    @Test
    public void savesEverythingWithoutListingFirst() throws Exception {
        for (String link : List.of("/one.rar", "/split.part1.rar")) {
            p = new Picker(new File(tmp.getRoot(), "all" + link));
            p.open(server.url(link), null);
            server.sent.set(0);
            Picker.Job j = everything();
            assertSaved(TestSeeder.IN_RAR);
            assertEquals(6, j.done.get());
            assertEquals(6, j.files);
            assertEquals(j.total, j.bytes.get());
            // Listing reads up to 64 KB per file at the same time.
            assertTrue("sent " + server.sent, server.sent.get() < 1_000_000);
            assertFalse(p.partial());
            assertEquals(6, everything().skipped);
            assertTrue(new File(p.root, "docs/a.txt").delete());
            assertEquals(5, everything().skipped);
            assertSaved(TestSeeder.IN_RAR);
        }
    }

    @Test
    public void continuesEverythingAfterAStop() throws Exception {
        for (String link : List.of("/one.rar", "/split.part1.rar")) {
            p = new Picker(new File(tmp.getRoot(), "all" + link));
            p.open(server.url(link), null);
            server.cut = 1 << 20;
            server.delay = 100;
            Picker.Options one = new Picker.Options();
            one.connections = 1;
            p.startAll(one, false);
            for (int i = 0; i < 400 && p.job().done.get() < 1; i++) Thread.sleep(20);
            p.stop();
            assertTrue(finish().done.get() < 6);
            assertEquals(List.of(), p.job().errors);
            server.delay = 0;

            p = new Picker(p.root); // As after a restart.
            p.open(server.url(link), null);
            assertTrue(everything().skipped > 0);
            assertSaved(TestSeeder.IN_RAR);
        }
    }

    @Test
    public void canChooseFromAListThatWasStopped() throws Exception {
        server.delay = 500;
        p.open(server.url("/one.rar"), null);
        p.look(0, new Picker.Options());
        Picker.Job j = p.job();
        for (int i = 0; i < 400 && j.in.items().size() < 2; i++) Thread.sleep(10);
        int early = j.in.items().size();
        assertTrue("found " + early, early >= 2 && early < 6 && j.running);
        assertTrue("" + j.in.searched, j.in.searched > 0 && j.in.searched < 1);
        p.stop();
        assertEquals(List.of(), finish().errors);
        assertTrue(p.partial());
        server.delay = 0;
        download("docs/b.txt");
        assertSaved("docs/b.txt");

        p.look(0, new Picker.Options()); // Finds the rest.
        finish();
        assertFalse(p.partial());
        assertEquals(6, p.entries().size());
    }

    @Test
    public void saysWhenTheListIsCutShort() throws Exception {
        server.delay = 300;
        p.open(server.url("/one.rar"), null);
        p.look(0, new Picker.Options());
        while (p.job().in.items().size() < 2) Thread.sleep(10);
        server.gone = true;
        assertEquals(1, finish().errors.size());
        assertTrue(p.partial());
        assertTrue(p.entries().size() >= 2);

        // Saves what it found, and doesn't claim that this is everything.
        Picker.Job j = everything();
        assertEquals(1, j.errors.size());
        assertTrue(p.partial());
        server.gone = false;
        server.delay = 0;
        everything();
        assertSaved(TestSeeder.IN_RAR);
    }

    /** Pretends that the disk has this size. Returns how much of it was used at most. */
    private long[] disk(long size) {
        long[] most = {0};
        WebRar.segmentSize = 32_768;
        WebRar.window = 65_536;
        WebRar.reserve = 0;
        WebRar.space = folder -> {
            long used = 0;
            try (var all = Files.walk(p.root.toPath())) {
                for (var f : all.toList()) if (Files.isRegularFile(f)) used += Files.size(f);
            } catch (java.io.IOException | java.io.UncheckedIOException e) {
                return size - most[0]; // A file was deleted in between.
            }
            synchronized (most) {
                most[0] = Math.max(most[0], used);
            }
            return size - used;
        };
        return most;
    }

    @Test
    public void needsLittleMoreSpaceThanTheFiles() throws Exception {
        // The files are 750 KB and the RARs 540 KB.
        for (String link : List.of("/one.rar", "/split.part1.rar")) {
            for (boolean all : new boolean[]{true, false}) {
                p = new Picker(new File(tmp.getRoot(), all + link));
                long[] most = disk(860_000);
                open(server.url(link));
                p.leave();
                Picker.Options o = new Picker.Options();
                if (all) p.startAll(o, false);
                else p.start(List.of(0, 1, 2, 3, 4, 5), o, false);
                while (p.job().running) {
                    WebRar.space.applyAsLong(null);
                    Thread.sleep(2);
                }
                assertSaved(TestSeeder.IN_RAR);
                assertTrue("used " + most[0], most[0] > 750_000 && most[0] < 860_000);
            }
        }
    }

    @Test
    public void saysEarlyThatSpaceIsMissing() throws Exception {
        disk(600_000);
        p.open(server.url("/split.part1.rar"), null);
        Picker.Job j = everything();
        assertEquals(1, j.errors.size());
        assertTrue(j.errors.get(0), j.errors.get(0).startsWith("Not enough space"));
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
