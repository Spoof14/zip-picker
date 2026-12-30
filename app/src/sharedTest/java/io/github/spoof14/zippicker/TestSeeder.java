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

    final SessionManager session = new SessionManager();
    final byte[] torrent;
    final String magnet;

    /**
     * @param kind v1 or hybrid (versions 1 and 2 in one). Both torrent files are ready-made, because
     *             creating one in here would replace Java's own signal handlers.
     */
    TestSeeder(File folder, String kind) throws IOException, InterruptedException {
        for (String name : NAMES) {
            File f = new File(folder, "album/" + name);
            Files.createDirectories(f.getParentFile().toPath());
            Files.write(f.toPath(), data(name));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = TestSeeder.class.getResourceAsStream("/" + kind + ".torrent")) {
            for (int b; (b = in.read()) >= 0; ) out.write(b);
        }
        torrent = out.toByteArray();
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

    /** In bytes per second, or 0 for no limit. The limit for all torrents skips this machine. */
    void limitSpeed(int limit) {
        session.find(TorrentInfo.bdecode(torrent).infoHash()).setUploadLimit(limit);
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
