package io.github.spoof14.zippicker;

import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Random;

/** A second torrent program that shares a folder of made-up files on this machine. */
class TestSeeder implements AutoCloseable {
    private static final int PORT = 16_881;
    static final String[] NAMES = {"a.bin", "big.bin", "c.bin", "empty", "sub/d.bin"};
    static final String[] RARS = {"one.rar", "split.part1.rar", "split.part2.rar",
            "split.part3.rar", "split.part4.rar"};
    /** What both RARs hold, in this order. */
    static final String[] IN_RAR = {"docs/a.txt", "docs/b.txt", "media/1.bin", "media/2.bin",
            "media/3.bin", "none"};

    final SessionManager session = new SessionManager();
    final byte[] torrent;
    final String magnet;

    /**
     * @param kind v1 or hybrid (versions 1 and 2 in one). Both torrent files are ready-made, because
     *             creating one in here would replace Java's own signal handlers.
     */
    TestSeeder(File folder, String kind) throws IOException, InterruptedException {
        this(write(folder), read(kind + ".torrent"));
    }

    /** @param folder already has the files of the torrent */
    TestSeeder(File folder, byte[] torrent) throws InterruptedException {
        this.torrent = torrent;
        SettingsPack settings = new SettingsPack().listenInterfaces("127.0.0.1:" + PORT);
        settings.setEnableDht(false);
        SessionParams params = new SessionParams(settings);
        params.setPosixDiskIO(); // As in Torrent.
        session.start(params);
        TorrentInfo info = TorrentInfo.bdecode(torrent);
        magnet = "magnet:?xt=urn:btih:" + info.infoHash().toHex() + "&x.pe=127.0.0.1:" + PORT;
        session.download(info, folder);
        for (int i = 0; i < 400; i++) {
            TorrentHandle h = session.find(info.infoHash());
            if (h != null && h.status().isSeeding()) return;
            Thread.sleep(50);
        }
        throw new AssertionError("The test files don't match the torrent.");
    }

    /** Two RARs: one.rar, and split.part*.rar, which is solid. See RarTest. */
    static TestSeeder rars(File folder) throws IOException, InterruptedException {
        for (String name : RARS) {
            File f = new File(folder, "rars/" + name);
            Files.createDirectories(f.getParentFile().toPath());
            Files.write(f.toPath(), read(name));
        }
        return new TestSeeder(folder, read("rars.torrent"));
    }

    private static File write(File folder) throws IOException {
        for (String name : NAMES) {
            File f = new File(folder, "album/" + name);
            Files.createDirectories(f.getParentFile().toPath());
            Files.write(f.toPath(), data(name));
        }
        return folder;
    }

    static byte[] read(String resource) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = TestSeeder.class.getResourceAsStream("/" + resource)) {
            for (int b; (b = in.read()) >= 0; ) out.write(b);
        }
        return out.toByteArray();
    }

    /** In bytes per second, or 0 for no limit. The limit for all torrents skips this machine. */
    void limitSpeed(int limit) {
        session.find(TorrentInfo.bdecode(torrent).infoHash()).setUploadLimit(limit);
    }

    /** The contents of a file in the RARs. Text compresses well, and the others don't. */
    static byte[] inRar(String name) {
        byte[] data = new byte[name.equals("none") ? 0 : 150_000];
        new Random(name.hashCode()).nextBytes(data);
        if (name.endsWith(".txt")) {
            for (int i = 0; i < data.length; i++) data[i] = (byte) ('a' + (data[i] & 3));
        }
        return data;
    }

    static byte[] data(String name) {
        int size = name.equals("empty") ? 0 : name.equals("big.bin") ? 24_000_000 : 300_000;
        byte[] data = new byte[size];
        new Random(name.hashCode()).nextBytes(data);
        return data;
    }

    @Override
    public void close() {
        session.stop();
    }
}
