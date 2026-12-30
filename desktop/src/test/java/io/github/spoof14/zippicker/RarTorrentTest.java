package io.github.spoof14.zippicker;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Gets files out of the RARs in a torrent, without saving the RARs. */
public class RarTorrentTest {
    static {
        Desktop.findTorrentLibrary();
    }

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();
    private TestSeeder seeder;
    private Picker p;

    @Before
    public void seed() throws Exception {
        seeder = TestSeeder.rars(tmp.newFolder("shared"));
        p = new Picker(new File(tmp.getRoot(), "out"));
        p.open(seeder.magnet, seeder.torrent);
    }

    @After
    public void stopSeeding() {
        seeder.close();
    }

    private int id(String name) {
        for (int i = 0; i < p.entries().size(); i++) if (p.entries().get(i).name.equals(name)) return i;
        throw new AssertionError(name);
    }

    private Picker.Job finish() throws InterruptedException {
        for (int i = 0; i < 800 && p.job().running; i++) Thread.sleep(50);
        assertFalse("still running: " + p.job().phase + ", " + p.job().bytes, p.job().running);
        return p.job();
    }

    private long look(String rar) throws Exception {
        p.look(id("rars/" + rar), new Picker.Options());
        Picker.Job j = finish();
        assertEquals(List.of(), j.errors);
        assertEquals("rars/" + rar, p.rarName());
        return j.received.get();
    }

    private Picker.Job download(String... names) throws Exception {
        p.start(Arrays.stream(names).map(this::id).toList(), new Picker.Options(), false);
        return finish();
    }

    private Set<String> saved() throws Exception {
        try (var all = Files.walk(p.root.toPath())) {
            return all.filter(Files::isRegularFile)
                    .map(f -> p.root.toPath().relativize(f).toString().replace('\\', '/'))
                    .collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private void assertSaved(String... names) throws Exception {
        assertEquals(Set.of(names), saved());
        for (String name : names) {
            assertArrayEquals(name, TestSeeder.inRar(name),
                    Files.readAllBytes(new File(p.root, name).toPath()));
        }
    }

    @Test
    public void savesOnlyTheChosenFileOfARar() throws Exception {
        long listed = look("one.rar");
        assertTrue("received " + listed, listed < 200_000);
        assertEquals(6, p.entries().size());
        Picker.Job j = download("media/2.bin", "none");
        assertEquals(List.of(), j.errors);
        assertEquals(2, j.done.get());
        // The file, and what is next to it in the same pieces of 16 KB.
        assertTrue("received " + j.received, j.received.get() < 200_000);
        assertSaved("media/2.bin", "none");
    }

    @Test
    public void unpacksASplitSolidRar() throws Exception {
        look("split.part1.rar");
        assertEquals(6, p.entries().size());
        Picker.Job j = download("docs/a.txt", "media/3.bin");
        assertEquals(List.of(), j.errors);
        assertSaved("docs/a.txt", "media/3.bin");
        // Those already there aren't downloaded again.
        j = download("docs/a.txt", "docs/b.txt");
        assertEquals(1, j.skipped);
        assertEquals(2, j.done.get());
        assertSaved("docs/a.txt", "docs/b.txt", "media/3.bin");
    }

    @Test
    public void continuesAStoppedDownload() throws Exception {
        look("one.rar");
        seeder.limitSpeed(100_000);
        p.start(List.of(id("media/1.bin"), id("media/2.bin"), id("media/3.bin")),
                new Picker.Options(), false);
        for (int i = 0; i < 200 && p.job().bytes.get() < 250_000; i++) Thread.sleep(50);
        p.stop();
        long had = finish().bytes.get();
        assertEquals(List.of(), p.job().errors);
        seeder.limitSpeed(0);

        // As after a restart.
        p = new Picker(p.root);
        p.open(seeder.magnet, seeder.torrent);
        look("one.rar");
        Picker.Job j = download("media/1.bin", "media/2.bin", "media/3.bin");
        assertEquals(List.of(), j.errors);
        assertTrue(had + " then " + j.received, had > 200_000 && j.received.get() < 300_000);
        assertSaved("media/1.bin", "media/2.bin", "media/3.bin");
    }

    @Test
    public void findsAndRepairsDamage() throws Exception {
        look("one.rar");
        download("media/1.bin", "media/2.bin");
        try (RandomAccessFile f = new RandomAccessFile(new File(p.root, "media/1.bin"), "rw")) {
            f.seek(70_000);
            f.write(new byte[100]);
        }
        p.check(List.of(), new Picker.Options());
        Picker.Job j = finish();
        assertEquals(List.of(id("media/1.bin")), j.damaged);
        assertEquals(1, j.done.get());
        download("media/1.bin", "media/2.bin");
        assertSaved("media/1.bin", "media/2.bin");
    }

    @Test
    public void leavesNothingBehindAfterOnlyLooking() throws Exception {
        look("split.part1.rar");
        p.leave();
        assertNull(p.rarName());
        assertEquals(5, p.entries().size());
        assertEquals(Set.of(), saved());
        // The RAR itself can still be downloaded.
        Picker.Job j = download("rars/one.rar");
        assertEquals(List.of(), j.errors);
        assertArrayEquals(TestSeeder.read("one.rar"),
                Files.readAllBytes(new File(p.root, "rars/one.rar").toPath()));
    }

    @Test
    public void canStopLooking() throws Exception {
        seeder.close(); // Nobody answers.
        p.look(id("rars/one.rar"), new Picker.Options());
        Thread.sleep(500);
        p.stop();
        assertEquals(List.of(), finish().errors);
        assertNull(p.rarName());
        assertEquals(Set.of(), saved());
    }
}
