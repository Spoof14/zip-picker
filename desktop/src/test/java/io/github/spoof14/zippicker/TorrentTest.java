package io.github.spoof14.zippicker;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.PeerInfo;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.swig.error_code;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Downloads a torrent from a second torrent program that runs inside the test. */
@RunWith(Parameterized.class)
public class TorrentTest {
    /** Version 1, and versions 1 and 2 in one. See TestSeeder. */
    @Parameterized.Parameters(name = "{0}")
    public static List<String> kinds() {
        return List.of("v1", "hybrid");
    }

    @Parameterized.Parameter
    public String kind;

    static {
        Desktop.findTorrentLibrary();
    }

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();
    private TestSeeder seeder;
    private Picker p;

    @Before
    public void seed() throws Exception {
        seeder = new TestSeeder(tmp.newFolder("shared"), kind);
        p = new Picker(new File(tmp.getRoot(), "out"));
    }

    @After
    public void stopSeeding() {
        seeder.close();
    }

    private int id(String name) {
        for (int i = 0; i < p.entries().size(); i++) {
            if (p.entries().get(i).name.equals("album/" + name)) return i;
        }
        throw new AssertionError(name);
    }

    private Picker.Job finish() throws InterruptedException {
        for (int i = 0; i < 800 && p.job().running; i++) Thread.sleep(50);
        assertFalse("still running: " + p.job().phase + ", " + p.job().bytes, p.job().running);
        return p.job();
    }

    private Picker.Job download(String... names) throws Exception {
        p.start(Arrays.stream(names).map(this::id).toList(), new Picker.Options(), false);
        return finish();
    }

    private Picker.Job check(String... names) throws Exception {
        p.check(Arrays.stream(names).map(this::id).toList(), new Picker.Options());
        return finish();
    }

    private File out(String name) {
        return new File(p.root, "album/" + name);
    }

    private Set<String> saved() throws IOException {
        Set<String> names = new HashSet<>();
        try (var all = Files.walk(p.root.toPath())) {
            all.filter(Files::isRegularFile).map(f -> f.getFileName().toString())
                    .filter(n -> !n.startsWith(".")).forEach(names::add);
        }
        return names;
    }

    @Test
    public void downloadsOnlyTheChosenFilesOfAMagnetLink() throws Exception {
        p.open(seeder.magnet, null);
        assertEquals(5, p.entries().size());
        Picker.Job j = download("c.bin", "empty", "sub/d.bin");
        assertEquals(List.of(), j.errors);
        assertEquals(3, j.done.get());
        assertEquals(j.total, j.bytes.get());
        assertEquals(Set.of("c.bin", "empty", "d.bin"), saved());
        assertArrayEquals(TestSeeder.data("c.bin"), Files.readAllBytes(out("c.bin").toPath()));
        assertArrayEquals(TestSeeder.data("sub/d.bin"), Files.readAllBytes(out("sub/d.bin").toPath()));

        // The files next to them aren't there, but what is shared with those was kept.
        assertEquals(List.of(), check("c.bin", "empty", "sub/d.bin").errors);
        assertEquals(3, p.job().done.get());
    }

    @Test
    public void continuesAStoppedDownload() throws Exception {
        p.open(seeder.magnet, null);
        p.start(List.of(id("big.bin")), new Picker.Options(), true);
        Thread.sleep(1500);
        assertEquals("starts paused", 0, p.job().received.get());
        seeder.limitSpeed(6_000_000);
        p.job().paused = false;
        for (int i = 0; i < 400 && p.job().bytes.get() < 8_000_000; i++) Thread.sleep(50);
        p.stop();
        assertEquals(0, finish().done.get());
        assertFalse("not finished yet", out("big.bin").exists());
        byte[] data = p.torrentData();
        String url = p.url();

        // As after a restart: opened from what was remembered, without asking anyone for the list.
        p = new Picker(p.root);
        p.open(url, data);
        seeder.limitSpeed(0);
        Picker.Job j = download("big.bin");
        assertEquals(List.of(), j.errors);
        assertTrue("received again: " + j.received, j.received.get() < 20_000_000);
        assertArrayEquals(TestSeeder.data("big.bin"), Files.readAllBytes(out("big.bin").toPath()));
        assertEquals(Set.of("big.bin"), saved());
    }

    @Test
    public void findsAndRepairsDamage() throws Exception {
        p.open(seeder.magnet, null);
        assertEquals(List.of(), download("a.bin", "big.bin", "c.bin").errors);
        try (var f = new RandomAccessFile(out("big.bin"), "rw")) {
            f.seek(12_000_000);
            f.write(~TestSeeder.data("big.bin")[12_000_000]);
        }
        Files.write(out("a.bin").toPath(), new byte[10]);
        assertTrue(out("c.bin").delete());
        p.check(List.of(id("a.bin"), id("big.bin"), id("c.bin")), new Picker.Options());
        Picker.Job j = finish();
        assertEquals(Set.of(id("a.bin"), id("big.bin")), new HashSet<>(j.damaged));
        assertEquals(List.of(id("c.bin")), j.missing);
        assertEquals(0, j.done.get());

        j = download("a.bin", "big.bin", "c.bin");
        assertEquals(List.of(), j.errors);
        assertTrue("only gets what is damaged: " + j.received, j.received.get() < 4_000_000);
        for (String name : List.of("a.bin", "big.bin", "c.bin")) {
            assertArrayEquals(TestSeeder.data(name), Files.readAllBytes(out(name).toPath()));
        }
        p.check(List.of(), new Picker.Options());
        assertEquals(3, finish().done.get());
    }

    /** Another program asks this app for the file while it downloads. Returns how much it got. */
    private long uploaded(boolean share) throws Exception {
        p = new Picker(new File(tmp.getRoot(), "share" + share));
        p.open(seeder.magnet, seeder.torrent);
        seeder.limitSpeed(3_000_000);
        SessionManager other = new SessionManager();
        // A different address, because only one connection per address is accepted.
        SettingsPack settings = new SettingsPack().listenInterfaces("127.0.0.2:16882");
        settings.setEnableDht(false);
        settings.setEnableLsd(false);
        SessionParams params = new SessionParams(settings);
        params.setPosixDiskIO(); // As in Torrent.
        other.start(params);
        try {
            Picker.Options o = new Picker.Options();
            o.share = share;
            p.start(List.of(id("big.bin")), o, false);
            for (int i = 0; i < 200 && p.job().bytes.get() < 3_000_000; i++) Thread.sleep(50);
            AddTorrentParams add = AddTorrentParams.parseMagnetUri(
                    seeder.magnet.replaceAll("x.pe=.*", "x.pe=127.0.0.1:6881"));
            TorrentInfo info = TorrentInfo.bdecode(seeder.torrent);
            add.setTorrentInfo(info);
            add.setInfoHashes(info.infoHashes());
            add.setSavePath(tmp.newFolder().getPath());
            add.swig().setFlags(add.swig().getFlags().or_(TorrentFlags.DISABLE_PEX)
                    .and_(TorrentFlags.PAUSED.inv()).and_(TorrentFlags.AUTO_MANAGED.inv()));
            TorrentHandle h = new TorrentHandle(
                    other.swig().add_torrent(add.swig(), new error_code()));
            boolean met = false;
            long got = 0;
            while (p.job().running) {
                for (PeerInfo peer : h.peerInfo()) {
                    // This app tells the seeder about the other program, which may then help it too.
                    if (!peer.ip().endsWith("127.0.0.1:6881")) continue;
                    met = true;
                    got = Math.max(got, peer.totalDownload());
                }
                Thread.sleep(50);
            }
            assertEquals(List.of(), finish().errors);
            assertTrue("connected", met);
            return got;
        } finally {
            other.stop();
        }
    }

    @Test
    public void sharesOnlyIfAsked() throws Exception {
        long shared = uploaded(true);
        assertTrue("shared " + shared, shared > 0);
        assertEquals(0, uploaded(false));
    }

    @Test
    public void opensTorrentFilesFromTheWeb() throws Exception {
        try (TestServer s = new TestServer(seeder.torrent)) {
            p.open(s.url("/file"), null);
            assertEquals(5, p.entries().size());
            assertArrayEquals(seeder.torrent, p.torrentData());
        }
        try (TestServer s = new TestServer(TestServer.sampleZip())) {
            p.open(s.url("/x.zip"), null);
            assertEquals(null, p.torrentData());
        }
        assertThrows(PickerException.class, () -> p.open("", new byte[]{'d', '1'}));
        assertThrows(PickerException.class, () -> p.open("magnet:?xt=nothing", null));
    }
}
