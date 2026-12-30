package io.github.spoof14.zippicker;

import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.swig.byte_span;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.int64_vector;
import org.libtorrent4j.swig.int_string_map;
import org.libtorrent4j.swig.settings_pack;
import org.libtorrent4j.swig.torrent_flags_t;
import org.libtorrent4j.swig.torrent_handle;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** An opened torrent. Connects to other people only while it is being opened or downloaded. */
class Torrent {
    private static final int MAX_FILE = 20 << 20, METADATA_SECONDS = 90;

    /** The state of the last session, with addresses that make finding peers faster next time. */
    private static byte[] sessionState;

    /** A magnet link that leads to the same torrent, or the link it was opened from. */
    final String url;
    /** The contents of the .torrent file. */
    final byte[] data;
    /** The position of each file in the torrent is kept in its offset. */
    final List<ZipIndex.Entry> entries = new ArrayList<>();
    private final TorrentInfo info;
    private final FileStorage files;

    private interface Use<T> {
        T with(SessionManager s) throws IOException, InterruptedException;
    }

    /** @param url may be empty if the data is from a file. */
    Torrent(String url, byte[] data) throws IOException {
        this.data = data;
        try {
            info = TorrentInfo.bdecode(data);
        } catch (IllegalArgumentException e) {
            throw new PickerException("This isn't a torrent file, or it's damaged.");
        } catch (LinkageError e) {
            throw unavailable();
        }
        files = info.files();
        String hash = info.hasV1() ? "urn:btih:" + info.infoHashes().swig().getV1().to_hex()
                : "urn:btmh:1220" + info.infoHashes().swig().getV2().to_hex();
        this.url = url.isEmpty() ? "magnet:?xt=" + hash : url;
        long id = Long.parseLong(info.infoHash().toHex().substring(0, 8), 16);
        for (int i = 0; i < files.numFiles(); i++) {
            if (files.padFileAt(i)) continue;
            ZipIndex.Entry e = new ZipIndex.Entry();
            e.name = files.filePath(i).replace('\\', '/');
            e.size = e.packed = files.fileSize(i);
            e.offset = i;
            e.crc = id; // Only keeps part files of different torrents apart.
            entries.add(e);
        }
    }

    long size() {
        return files.totalSize();
    }

    private static PickerException unavailable() {
        return new PickerException("Torrents don't work on this device.");
    }

    static boolean isMagnet(String url) {
        return url.regionMatches(true, 0, "magnet:", 0, 7);
    }

    /** Gets the list of files from other people who have the torrent. */
    static Torrent fromMagnet(String url) throws IOException {
        AddTorrentParams p;
        try {
            p = AddTorrentParams.parseMagnetUri(url);
        } catch (IllegalArgumentException e) {
            throw new PickerException("This magnet link isn't valid.");
        } catch (LinkageError e) {
            throw unavailable();
        }
        byte[] data = session(s -> {
            p.setSavePath(System.getProperty("java.io.tmpdir"));
            p.swig().setFlags(running(p).or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD));
            TorrentHandle h = add(s, p);
            for (int i = 0; i < METADATA_SECONDS * 5; i++) {
                if (h.status().hasMetadata()) {
                    // Not the library's own way, which fails for torrents of version 2.
                    byte_span info = h.torrentFile().swig().get_info_section();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    out.write("d4:info".getBytes(StandardCharsets.US_ASCII));
                    for (long at = 0; at < info.size(); at++) out.write(info.at(at));
                    out.write('e');
                    return out.toByteArray();
                }
                Thread.sleep(200);
            }
            return null;
        });
        if (data == null) {
            throw new PickerException("Found nobody who shares this torrent right now. Try again later.");
        }
        return new Torrent(url, data);
    }

    /** Opens a link to a .torrent file. Returns null if it leads to something else. */
    static Torrent fromLink(String url) throws IOException {
        URL target = new URL(url);
        for (int hop = 0; hop < 10; hop++) {
            HttpURLConnection c = (HttpURLConnection) target.openConnection();
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(30_000);
                c.setReadTimeout(30_000);
                c.setRequestProperty("User-Agent", "ZipPicker/1.0");
                int code = c.getResponseCode();
                String location = c.getHeaderField("Location");
                if (code >= 300 && code < 400 && location != null) {
                    target = new URL(target, location);
                    if (!target.getProtocol().matches("https?")) return null;
                    continue;
                }
                if (code != 200) return null;
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        // Torrent files are a dictionary, which starts with "d" and a number.
                        if (out.size() == 0 && buf[0] != 'd') return null;
                        out.write(buf, 0, n);
                        if (out.size() > MAX_FILE) return null;
                    }
                    return out.size() == 0 ? null : new Torrent(url, out.toByteArray());
                }
            } finally {
                c.disconnect();
            }
        }
        return null;
    }

    /** Runs one thing at a time with a connection to the torrent network, and then disconnects. */
    private static <T> T session(Use<T> use) throws IOException {
        synchronized (Torrent.class) {
            SessionManager s = null;
            try {
                s = new SessionManager();
                SessionParams params = sessionState == null
                        ? new SessionParams() : new SessionParams(sessionState);
                SettingsPack settings = params.getSettings();
                // Doesn't open ports in the user's router.
                settings.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false);
                settings.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false);
                settings.stopTrackerTimeout(1);
                // While looking inside a RAR, everything asked for so far is often complete. That
                // is no reason to leave the people it came from.
                settings.setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false);
                // Others may still count a killed app as connected for a while. Tries again sooner
                // than the usual minute.
                settings.setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), 10);
                params.setSettings(settings);
                // The default maps files into memory, and for that replaces the SIGSEGV handler that
                // Java itself needs. That crashes the app.
                params.setPosixDiskIO();
                s.start(params);
                return use.with(s);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PickerException("Interrupted.");
            } catch (LinkageError e) {
                throw unavailable();
            } finally {
                if (s != null && s.isRunning()) {
                    sessionState = s.saveState();
                    s.stop();
                }
            }
        }
    }

    /** Where a file is until it is complete: beside its final place, or there if one exists. */
    private static File current(Picker.Job j, ZipIndex.Entry e) throws PickerException {
        File target = j.target(e);
        return target.isFile() ? target : j.partFile(e);
    }

    private static String relative(Picker.Job j, File f) {
        return j.root.toPath().relativize(f.toPath()).toString();
    }

    private AddTorrentParams params(File folder) {
        AddTorrentParams p;
        try {
            p = isMagnet(url) ? AddTorrentParams.parseMagnetUri(url) : new AddTorrentParams();
        } catch (IllegalArgumentException e) {
            p = new AddTorrentParams();
        }
        p.setTorrentInfo(info);
        p.setInfoHashes(info.infoHashes()); // A magnet link may have only one of two.
        p.setSavePath(folder.getPath());
        return p;
    }

    /** Adds the torrent with only the given files. Those already there are checked first. */
    private TorrentHandle add(SessionManager s, Picker.Job j, Iterable<ZipIndex.Entry> wanted,
                              boolean offline) throws IOException {
        AddTorrentParams p = params(j.root);
        Priority[] priorities = Priority.array(Priority.IGNORE, files.numFiles());
        // Every name is replaced, so that a torrent can't choose where its files go. Files that
        // aren't wanted are never created.
        int_string_map names = new int_string_map();
        for (int i = 0; i < priorities.length; i++) names.put(i, ".unused/" + i);
        for (ZipIndex.Entry e : wanted) {
            priorities[(int) e.offset] = Priority.DEFAULT;
            names.put((int) e.offset, relative(j, current(j, e)));
        }
        p.filePriorities(priorities);
        p.swig().set_renamed_files(names);
        torrent_flags_t flags = running(p);
        if (offline) {
            flags = flags.or_(TorrentFlags.STOP_WHEN_READY).or_(TorrentFlags.UPLOAD_MODE)
                    .or_(TorrentFlags.DISABLE_DHT).or_(TorrentFlags.DISABLE_LSD)
                    .or_(TorrentFlags.DISABLE_PEX);
            p.setTrackers(new ArrayList<>());
        }
        p.swig().setFlags(flags);
        return add(s, p);
    }

    /** The usual flags, but started and stopped only by this app. */
    private static torrent_flags_t running(AddTorrentParams p) {
        return p.swig().getFlags().and_(TorrentFlags.AUTO_MANAGED.inv())
                .and_(TorrentFlags.PAUSED.inv());
    }

    private static TorrentHandle add(SessionManager s, AddTorrentParams p) throws IOException {
        error_code error = new error_code();
        torrent_handle h = s.swig().add_torrent(p.swig(), error);
        if (error.value() != 0) throw new PickerException("Can't start: " + error.message());
        return new TorrentHandle(h);
    }

    private static boolean checking(TorrentStatus status) {
        return status.state() == TorrentStatus.State.CHECKING_FILES
                || status.state() == TorrentStatus.State.CHECKING_RESUME_DATA;
    }

    private static void failOnError(TorrentStatus status) throws PickerException {
        if (status.errorCode().isError()) {
            throw new PickerException("Can't continue: " + status.errorCode().getMessage() + ".");
        }
    }

    /** Downloads the files, then stops sharing. Returns early if the user stops it. */
    void download(Picker.Job j, List<ZipIndex.Entry> todo) throws IOException {
        List<ZipIndex.Entry> wanted = new ArrayList<>(), complete = new ArrayList<>();
        for (ZipIndex.Entry e : todo) {
            File target = j.target(e);
            Files.createDirectories(target.getParentFile().toPath());
            if (e.size == 0) {
                Files.write(target.toPath(), new byte[0]);
                j.done.incrementAndGet();
                continue;
            }
            if (target.length() > e.size) {
                try (RandomAccessFile f = new RandomAccessFile(target, "rw")) {
                    f.setLength(e.size);
                }
            }
            wanted.add(e);
        }
        if (wanted.isEmpty()) return;
        j.phase = "Connecting";
        try {
            session(s -> {
                share(s, j.share);
                TorrentHandle h = add(s, j, wanted, false);
                Settings settings = new Settings(s, h, j);
                List<ZipIndex.Entry> left = new ArrayList<>(wanted);
                while (!j.stop) {
                    settings.apply();
                    TorrentStatus status = h.status();
                    failOnError(status);
                    if (checking(status)) {
                        j.phase = "Checking what's already here";
                    } else {
                        j.phase = status.numPeers() == 0 ? "Looking for people who share this" : null;
                        j.received.set(status.totalPayloadDownload());
                        j.bytes.set(Math.min(status.totalWantedDone(), j.total));
                        update(j, h, left, complete);
                        if (left.isEmpty()) {
                            j.bytes.set(j.total);
                            j.phase = null;
                            break;
                        }
                    }
                    Thread.sleep(400);
                }
                return null;
            });
        } finally {
            j.active.clear();
            // Usually renamed already.
            for (ZipIndex.Entry e : complete) {
                File part = j.partFile(e);
                if (part.exists()) Files.move(part.toPath(), j.target(e).toPath());
            }
        }
    }

    /** Applies what the user changes during a download. */
    private static class Settings {
        private final SessionManager s;
        private final TorrentHandle h;
        private final Picker.Job j;
        private boolean share, paused;
        private long limit;

        Settings(SessionManager s, TorrentHandle h, Picker.Job j) {
            this.s = s;
            this.h = h;
            this.j = j;
            share = j.share;
        }

        void apply() {
            if (paused != j.paused) {
                paused = j.paused;
                if (paused) h.pause();
                else h.resume();
            }
            if (share != j.share) {
                share = j.share;
                share(s, share);
            }
            if (limit != j.speedLimit) {
                limit = j.speedLimit;
                s.downloadRateLimit((int) Math.min(limit, Integer.MAX_VALUE));
                s.uploadRateLimit((int) Math.min(limit, Integer.MAX_VALUE));
            }
        }
    }

    /** An opened RAR in this torrent. */
    static class Inside {
        final String name;
        final List<ZipIndex.Entry> volumes;
        /** Holds the needed parts of the RAR until its files are unpacked. */
        final File work;
        List<Rar.Item> items;
        /** For each volume, the pieces that were needed to list its files. */
        final List<Set<Integer>> seen = new ArrayList<>();
        /** Whether the folder is needed later, to continue a download. */
        volatile boolean keep;

        Inside(List<ZipIndex.Entry> volumes, File work) {
            this.volumes = volumes;
            this.work = work;
            name = volumes.get(0).name;
            keep = work.exists();
            for (int i = 0; i < volumes.size(); i++) seen.add(new TreeSet<>());
        }

        /** The same RAR, with its needed parts in another folder. */
        Inside movedTo(File folder) {
            Inside in = new Inside(volumes, folder);
            in.items = items;
            for (int i = 0; i < seen.size(); i++) in.seen.get(i).addAll(seen.get(i));
            return in;
        }

        long size() {
            long size = 0;
            for (ZipIndex.Entry e : volumes) size += e.size;
            return size;
        }
    }

    private interface Reading {
        void from(Volumes v) throws IOException, InterruptedException;
    }

    /** Reads the RAR's data from the work folder. Asks others for the pieces that aren't there. */
    private class Volumes implements Rar.Source {
        private final Picker.Job j;
        private final Inside in;
        private final TorrentHandle h;
        private final RandomAccessFile[] open;
        private final BitSet have = new BitSet();

        Volumes(Picker.Job j, Inside in, TorrentHandle h) {
            this.j = j;
            this.in = in;
            this.h = h;
            open = new RandomAccessFile[in.volumes.size()];
        }

        @Override
        public int volumes() {
            return open.length;
        }

        @Override
        public long size(int volume) {
            return in.volumes.get(volume).size;
        }

        boolean have(int piece) {
            if (!have.get(piece) && h.havePiece(piece)) have.set(piece);
            return have.get(piece);
        }

        boolean ready(Rar.Item e) {
            for (long[] range : e.ranges) {
                for (int p : pieces(in, range)) if (!have(p)) return false;
            }
            return true;
        }

        @Override
        public void read(int volume, long at, byte[] buf, int offset, int length) throws IOException {
            for (int p : pieces(in, new long[]{volume, at, at + length})) {
                if (in.items == null) in.seen.get(volume).add(p);
                if (!have(p)) {
                    h.piecePriority(p, Priority.TOP_PRIORITY);
                    h.setPieceDeadline(p, 0);
                }
                while (!have(p)) pause();
            }
            if (j.stop) throw new PickerException("Stopped.");
            if (open[volume] == null) open[volume] = new RandomAccessFile(volume(in, volume), "r");
            open[volume].seek(at);
            open[volume].readFully(buf, offset, length);
        }

        private void pause() throws PickerException {
            if (j.stop) throw new PickerException("Stopped.");
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PickerException("Stopped.");
            }
        }

        void close() throws IOException {
            for (RandomAccessFile f : open) if (f != null) f.close();
        }
    }

    private static File volume(Inside in, int number) {
        return new File(in.work, number + 1 + ".rar");
    }

    /** The pieces with some data of a volume, given as its number, start and end. */
    private List<Integer> pieces(Inside in, long[] range) {
        long start = files.fileOffset((int) in.volumes.get((int) range[0]).offset);
        List<Integer> pieces = new ArrayList<>();
        if (range[2] == range[1]) return pieces;
        for (long p = (start + range[1]) / files.pieceLength();
             p <= (start + range[2] - 1) / files.pieceLength(); p++) {
            pieces.add((int) p);
        }
        return pieces;
    }

    /** Finds out which files are in a RAR. Downloads only the pieces that tell about them. */
    void look(Picker.Job j, Inside in) throws IOException {
        Set<Integer> pieces = new TreeSet<>();
        for (int i = 0; i < in.volumes.size(); i++) {
            // These are always needed, so asks for all of them at once.
            long size = in.volumes.get(i).size;
            if (size == 0) throw new PickerException("This RAR is empty.");
            pieces.addAll(pieces(in, new long[]{i, 0, 1}));
            pieces.addAll(pieces(in, new long[]{i, size - 1, size}));
        }
        List<List<Rar.Item>> found = new ArrayList<>();
        inside(j, in, pieces, v -> found.add(Rar.list(v)));
        if (!found.isEmpty()) in.items = found.get(0);
    }

    /** Downloads the parts of a RAR that some of its files need, and unpacks these files. */
    void download(Picker.Job j, Inside in, List<ZipIndex.Entry> todo) throws IOException {
        Set<ZipIndex.Entry> wanted = new HashSet<>(todo);
        List<List<Rar.Item>> groups = Rar.groups(in.items, wanted);
        Set<Integer> pieces = new TreeSet<>();
        for (List<Rar.Item> group : groups) {
            for (Rar.Item e : group) {
                pieces.addAll(in.seen.get(e.volume));
                for (long[] range : e.ranges) {
                    pieces.addAll(in.seen.get((int) range[0]));
                    pieces.addAll(pieces(in, range));
                }
            }
        }
        inside(j, in, pieces, v -> Rar.unpack(v, groups, wanted, v::ready, () -> j.stop, new Rar.Save() {
            @Override
            public void file(Rar.Item e, Rar.Data data) throws IOException {
                j.active.add(e.name);
                try {
                    Picker.save(j, e, data);
                    j.done.incrementAndGet();
                } finally {
                    j.active.remove(e.name);
                }
            }

            @Override
            public void failed(Rar.Item e, String why) {
                j.errors.add(e.name.substring(e.name.lastIndexOf('/') + 1) + ": " + why);
            }
        }));
    }

    /** Reads from a RAR on another thread, while this one keeps the download going. */
    private void inside(Picker.Job j, Inside in, Set<Integer> pieces, Reading use) throws IOException {
        Files.createDirectories(in.work.toPath());
        j.phase = "Connecting";
        session(s -> {
            share(s, j.share);
            AddTorrentParams p = params(in.work);
            Priority[] wantedFiles = Priority.array(Priority.IGNORE, files.numFiles());
            int_string_map names = new int_string_map();
            for (int i = 0; i < wantedFiles.length; i++) names.put(i, ".unused/" + i);
            for (int i = 0; i < in.volumes.size(); i++) {
                int file = (int) in.volumes.get(i).offset;
                wantedFiles[file] = Priority.DEFAULT;
                names.put(file, volume(in, i).getName());
            }
            Priority[] wantedPieces = Priority.array(Priority.IGNORE, info.numPieces());
            for (int piece : pieces) wantedPieces[piece] = Priority.DEFAULT;
            p.filePriorities(wantedFiles);
            p.piecePriorities(wantedPieces);
            p.swig().set_renamed_files(names);
            p.swig().setFlags(running(p));
            TorrentHandle h = add(s, p);
            Settings settings = new Settings(s, h, j);
            Volumes v = new Volumes(j, in, h);
            Throwable[] failure = new Throwable[1];
            Thread reader = new Thread(() -> {
                try {
                    use.from(v);
                } catch (Throwable e) {
                    failure[0] = e;
                }
            }, "rar");
            reader.start();
            try {
                while (reader.isAlive() && !j.stop) {
                    settings.apply();
                    TorrentStatus status = h.status();
                    failOnError(status);
                    if (checking(status)) {
                        j.phase = "Checking what's already here";
                    } else {
                        long total = status.totalWanted(), done = Math.min(status.totalWantedDone(), total);
                        j.phase = done >= total ? j.looking ? "Reading the list" : "Unpacking"
                                : status.numPeers() == 0 ? "Looking for people who share this" : null;
                        j.received.set(status.totalPayloadDownload());
                        j.total = total;
                        j.bytes.set(done);
                    }
                    reader.join(300);
                }
            } catch (IOException | RuntimeException e) {
                j.stop = true; // So that the reader ends too.
                throw e;
            } finally {
                reader.join();
                v.close();
            }
            if (j.stop) return null;
            if (failure[0] instanceof IOException) throw (IOException) failure[0];
            if (failure[0] instanceof OutOfMemoryError) throw new PickerException("This RAR needs more "
                    + "memory than this device allows.");
            if (failure[0] != null) throw new PickerException("Something went wrong: " + failure[0]);
            return null;
        });
    }

    /**
     * Without sharing, every request for data is refused: more than -1 waiting is too many. Having no
     * upload slots isn't enough: with that alone, sharesOnlyIfAsked still got data.
     */
    private static void share(SessionManager s, boolean on) {
        SettingsPack usual = SettingsPack.defaultSettings(), change = new SettingsPack();
        int slots = settings_pack.int_types.unchoke_slots_limit.swigValue();
        int waiting = settings_pack.int_types.max_allowed_in_request_queue.swigValue();
        change.setInteger(slots, on ? usual.getInteger(slots) : 0);
        change.setInteger(waiting, on ? usual.getInteger(waiting) : -1);
        s.applySettings(change);
    }

    /** Gives files their real name once all of their data has been verified. */
    private void update(Picker.Job j, TorrentHandle h, List<ZipIndex.Entry> left,
                        List<ZipIndex.Entry> complete) throws PickerException {
        int64_vector have = h.swig().file_progress(torrent_handle.piece_granularity);
        for (ZipIndex.Entry e : new ArrayList<>(left)) {
            long n = have.get((int) e.offset);
            if (n < e.size) {
                if (n > 0) j.active.add(e.name);
                continue;
            }
            if (!j.target(e).exists()) h.renameFile((int) e.offset, relative(j, j.target(e)));
            left.remove(e);
            complete.add(e);
            j.active.remove(e.name);
            j.done.incrementAndGet();
        }
    }

    interface Result {
        /** @param problem what is wrong with the file, or null */
        void of(ZipIndex.Entry e, String problem);
    }

    /** Checks saved files against the torrent, without connecting to anyone. */
    void check(Picker.Job j, List<ZipIndex.Entry> todo, Result result) throws IOException {
        Set<Integer> open = new HashSet<>();
        for (ZipIndex.Entry e : entries) {
            if (j.target(e).length() == e.size) open.add((int) e.offset);
        }
        // A piece can hold the end of one file and the start of the next. Then both are needed.
        Set<Integer> needed = new TreeSet<>();
        List<ZipIndex.Entry> right = new ArrayList<>();
        for (ZipIndex.Entry e : todo) {
            int i = (int) e.offset;
            if (!open.contains(i)) {
                result.of(e, Picker.wrongSize(j.target(e).length(), e.size));
            } else if (e.size == 0) {
                result.of(e, null);
            } else {
                right.add(e);
                needed.addAll(inPiece(firstPiece(i)));
                needed.addAll(inPiece(lastPiece(i)));
            }
        }
        needed.retainAll(open);
        if (right.isEmpty()) return;
        List<ZipIndex.Entry> read = new ArrayList<>();
        for (ZipIndex.Entry e : entries) if (needed.contains((int) e.offset)) read.add(e);
        j.total = files.totalSize();
        j.bytes.set(0);
        session(s -> {
            TorrentHandle h = add(s, j, read, true);
            TorrentStatus status = h.status();
            while (checking(status)) {
                if (j.stop) return null;
                failOnError(status);
                j.bytes.set((long) (status.progress() * j.total));
                j.received.set(j.bytes.get());
                Thread.sleep(200);
                status = h.status();
            }
            failOnError(status);
            for (ZipIndex.Entry e : right) {
                boolean bad = false, sure = false;
                for (int p = firstPiece((int) e.offset); p <= lastPiece((int) e.offset); p++) {
                    if (h.havePiece(p)) continue;
                    bad = true;
                    sure |= needed.containsAll(inPiece(p));
                }
                result.of(e, !bad ? null : sure ? "Damaged, its checksum doesn't match."
                        : "May be damaged. Part of it can't be checked without the files next to it.");
            }
            return null;
        });
        j.bytes.set(j.total);
    }

    private int firstPiece(int file) {
        return (int) (files.fileOffset(file) / files.pieceLength());
    }

    private int lastPiece(int file) {
        return (int) ((files.fileOffset(file) + files.fileSize(file) - 1) / files.pieceLength());
    }

    /** The files that have data in a piece. */
    private Set<Integer> inPiece(int piece) {
        Set<Integer> found = new HashSet<>();
        long start = (long) piece * files.pieceLength();
        long end = Math.min(start + files.pieceLength(), files.totalSize());
        for (int i = files.fileIndexAtOffset(start); i < files.numFiles()
                && files.fileOffset(i) < end; i++) {
            if (files.fileSize(i) > 0 && !files.padFileAt(i)) found.add(i);
        }
        return found;
    }
}
