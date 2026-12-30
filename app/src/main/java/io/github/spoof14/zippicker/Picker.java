package io.github.spoof14.zippicker;

import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * The opened ZIP, torrent or RAR, and the current download. Has no Android code, so it
 * runs in plain unit tests.
 */
class Picker {
    /** What the user chose in the settings. */
    static class Options {
        int connections = 4;
        /** Where to save, or null for the usual folder. */
        File folder;
        /** Saves all files in one folder, instead of the folders they have in the ZIP. */
        boolean flat;
        boolean wifiOnly;
        /** Bytes per second, or 0 for no limit. */
        long speedLimit;
        /** Whether to upload parts of a torrent to others while it downloads. */
        boolean share;
    }

    /** Progress of one download or check. Written by its worker threads, read by the screen. */
    static class Job {
        final long began = System.nanoTime();
        final List<String> errors = new CopyOnWriteArrayList<>();
        final File root;
        final boolean flat;
        /** Checks files that are already saved, instead of downloading. Done then counts good files. */
        boolean checking;
        /** Finds out what is in a RAR, instead of downloading. */
        boolean looking;
        /** Some files were only checked by size, because the RAR has no usual checksum for them. */
        volatile boolean sizeOnly;
        /** Saves everything in a RAR, without showing the files first. */
        boolean everything;
        /** Set when a download has failed, so that it needn't look for more files. */
        volatile boolean stopFinding;
        /** The RAR that is being searched or downloaded, or null. */
        volatile Rar.Opened in;
        /** Something to tell the user during the download, or null. */
        volatile String note;
        /** How many bytes of files were unpacked from a RAR. */
        final AtomicLong unpacked = new AtomicLong();
        /** What a check found, as positions in the list of files. */
        final List<Integer> damaged = new CopyOnWriteArrayList<>(), missing = new ArrayList<>();
        volatile boolean wifiOnly;
        volatile long speedLimit;
        volatile boolean share;
        private long nextRead = System.nanoTime();
        volatile int files, skipped;
        volatile long total;
        /** Paused is set from outside, while wifiOnly is on and there is no Wi-Fi. */
        volatile boolean running = true, stop, paused;
        /** What a torrent is doing when it isn't receiving data, or null. */
        volatile String phase;
        final Set<String> active = ConcurrentHashMap.newKeySet();
        final AtomicInteger done = new AtomicInteger();
        /** Progress towards total, and the part of it that came over the network this time. */
        final AtomicLong bytes = new AtomicLong(), received = new AtomicLong();

        /** How many files and connections run at once. Can change during the download. */
        private int lanes;
        private final ThreadPoolExecutor fileThreads;
        final ThreadPoolExecutor network;
        private final Pieces pieces;

        Job(File root, boolean flat, boolean wifiOnly, int connections) {
            lanes = limit(connections);
            fileThreads = pool(lanes);
            network = pool(lanes);
            pieces = new Pieces(lanes + 2);
            this.root = root;
            this.flat = flat;
            this.wifiOnly = wifiOnly;
        }

        /** Waits as long as needed to keep all connections together under the speed limit. */
        void slowDown(int bytes) {
            long limit = speedLimit, wait;
            if (limit <= 0) return;
            synchronized (pieces) {
                long now = System.nanoTime();
                nextRead = Math.max(nextRead, now) + bytes * 1_000_000_000L / limit;
                wait = nextRead - now;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static int limit(int connections) {
            return Math.max(1, Math.min(connections, MAX_CONNECTIONS));
        }

        private static ThreadPoolExecutor pool(int size) {
            return (ThreadPoolExecutor) Executors.newFixedThreadPool(size);
        }

        /** More start at once. Fewer applies as the files and pieces under way finish. */
        synchronized void setConnections(int connections) {
            int n = limit(connections);
            pieces.change(n - lanes);
            for (ThreadPoolExecutor p : Arrays.asList(fileThreads, network)) {
                // The core size may never be above the maximum, not even in between.
                p.setMaximumPoolSize(Math.max(n, lanes));
                p.setCorePoolSize(n);
                p.setMaximumPoolSize(n);
            }
            lanes = n;
        }

        /**
         * Large files are fetched in pieces of this size, several at a time. With many connections
         * they are smaller, so that all pieces in memory stay around 40 MB.
         */
        private synchronized int pieceSize() {
            return Math.min(4 << 20, (40 << 20) / (lanes + 2));
        }

        /** Where a file will be saved. */
        File target(ZipIndex.Entry e) throws PickerException {
            return safePath(root, flat ? shortName(e) : e.name);
        }

        /**
         * Holds a file's data as it is in the ZIP until all of it has arrived, so that a later
         * download can continue it. The checksum in the name keeps different files with one name
         * apart.
         */
        File partFile(ZipIndex.Entry e) throws PickerException {
            return new File(String.format(Locale.ROOT, "%s.%08x.part", target(e), e.crc));
        }

        double seconds() {
            return (System.nanoTime() - began) / 1e9;
        }
    }

    static final int MAX_CONNECTIONS = 32;
    /** Reading many files at once would only slow down the storage. */
    private static final int CHECKS_AT_ONCE = 2;

    static {
        // Otherwise only 5 connections are kept for reuse, and the rest reconnect for every piece.
        System.setProperty("http.maxConnections", String.valueOf(MAX_CONNECTIONS));
    }

    /** Limits how many pieces are in memory: those arriving, and two waiting to be saved. */
    private static class Pieces extends Semaphore {
        Pieces(int permits) {
            super(permits, true);
        }

        void change(int by) {
            if (by > 0) release(by);
            else reducePermits(-by);
        }
    }

    final File root;
    /** Where the files come from. All but one of these are null. */
    private Remote remote;
    private Torrent torrent;
    private WebRar web;
    /** The RAR in the torrent, or on the web, whose files are listed, or null. */
    private Rar.Opened rar;
    private List<? extends ZipIndex.Entry> entries;
    private volatile Job job;
    /** Files that a check found damaged. They are downloaded again even if their size is right. */
    private final Set<File> damaged = ConcurrentHashMap.newKeySet();

    Picker(File root) {
        this.root = root;
    }

    Job job() {
        return job;
    }

    synchronized List<? extends ZipIndex.Entry> entries() {
        return entries;
    }

    synchronized String url() {
        return torrent != null ? torrent.url : web != null ? web.url : remote.url;
    }

    synchronized long zipSize() {
        if (rar != null) return rar.size();
        if (web != null) return web.volumes.stream().mapToLong(e -> e.size).sum();
        return torrent != null ? torrent.size() : remote.size();
    }

    /** The RAR whose files are listed, or null. */
    synchronized String rarName() {
        return rar == null ? null : rar.name;
    }

    /** The RAR on the web that is open, or null. */
    synchronized String webName() {
        return web == null ? null : web.volumes.get(0).name;
    }

    /** Whether a RAR on the web is open, but its files aren't known yet. */
    synchronized boolean unlisted() {
        return web != null && rar == null;
    }

    /** The files in the list that can be looked into, each with all of its volumes. */
    synchronized Map<ZipIndex.Entry, List<ZipIndex.Entry>> rars() {
        return torrent == null || rar != null ? new HashMap<>() : Rar.find(torrent.entries);
    }

    /**
     * Replaces the list with the files in a RAR, once these are known.
     *
     * @param id which file of the torrent it is. Means nothing for a RAR on the web.
     */
    synchronized void look(int id, Options options) throws IOException {
        requireIdle();
        List<ZipIndex.Entry> volumes = web != null ? web.volumes : rars().get(entries.get(id));
        if (volumes == null) throw new PickerException("This isn't the first part of a RAR.");
        Job j = new Job(options.folder == null ? root : options.folder, options.flat, options.wifiOnly, 1);
        j.looking = true;
        j.speedLimit = options.speedLimit;
        j.share = options.share;
        Rar.Host host = web != null ? web : torrent;
        Rar.Opened in = new Rar.Opened(volumes, workFolder(j, volumes));
        j.in = in;
        job = j;
        new Thread(() -> run(j, () -> {
            try {
                host.look(j, in);
            } finally {
                show(in);
            }
        }), "look").start();
    }

    /** Lists the files that were found in a RAR, which may not be all if the search was stopped. */
    private synchronized void show(Rar.Opened in) {
        List<Rar.Item> items = in.items();
        if (items.isEmpty()) {
            cleanUp(in);
            return;
        }
        rar = in;
        entries = items;
        damaged.clear();
    }

    /** Whether not all files of the listed RAR are known. */
    synchronized boolean partial() {
        return rar != null && !rar.complete();
    }

    /** Saves everything in the RAR on the web that is open. */
    synchronized void startAll(Options options, boolean paused) throws IOException {
        requireIdle();
        if (web == null) throw new PickerException("Open a link to a RAR first.");
        File folder = options.folder == null ? root : options.folder;
        makeFolder(folder);
        Job j = new Job(folder, options.flat, options.wifiOnly, options.connections);
        j.everything = true;
        j.paused = paused;
        j.speedLimit = options.speedLimit;
        WebRar from = web;
        File work = workFolder(j, from.volumes);
        // Uses the list if there is one. Otherwise it's made during the download.
        boolean listed = rar != null && rar.complete();
        if (rar != null && !work.equals(rar.work)) cleanUp(rar);
        Rar.Opened in = listed ? rar : new Rar.Opened(from.volumes, work);
        in.work = work;
        in.keep = true;
        j.in = in;
        Map<String, Rar.Item> paths = new HashMap<>();
        job = j;
        new Thread(() -> run(j, () -> {
            try {
                Map<Rar.Item, Boolean> choices = new HashMap<>();
                from.downloadAll(j, in, e -> {
                    // Can be asked more than once.
                    if (!choices.containsKey(e)) choices.put(e, choose(j, e, paths));
                    return choices.get(e);
                });
                if (!j.stop) delete(in.work);
            } finally {
                show(in);
            }
        }), "download").start();
    }

    /** Returns whether to save a file, or null if it can't be. */
    private Boolean choose(Job j, Rar.Item e, Map<String, Rar.Item> paths) {
        j.files++;
        try {
            if (!e.supported()) throw new PickerException(e.problem());
            if (paths.put(j.target(e).getPath().toLowerCase(Locale.ROOT), e) != null) {
                throw new PickerException("Another file has the same name.");
            }
            if (!have(j, e)) return true;
            j.skipped++;
            j.done.incrementAndGet();
            return false;
        } catch (PickerException ex) {
            j.errors.add(shortName(e) + ": " + ex.getMessage());
            // Those after it may still need it.
            return e.supported() ? false : null;
        }
    }

    private static void makeFolder(File folder) throws PickerException {
        if (!folder.isDirectory() && !folder.mkdirs()) {
            throw new PickerException("Can't create the folder " + folder + ". Choose another one "
                    + "in Settings.");
        }
    }

    private static File workFolder(Job j, List<ZipIndex.Entry> volumes) throws PickerException {
        ZipIndex.Entry first = volumes.get(0);
        return safePath(j.root, String.format(Locale.ROOT, "%s.%08x.part", shortName(first), first.crc));
    }

    /** Goes back from a RAR to the torrent it is in. */
    synchronized void leave() throws PickerException {
        requireIdle();
        if (rar == null || torrent == null) return;
        use(torrent);
    }

    private static void cleanUp(Rar.Opened in) {
        if (in != null && !in.keep) delete(in.work);
    }

    private static long size(File folder) {
        File[] all = folder.listFiles();
        long size = 0;
        if (all != null) for (File f : all) size += f.length();
        return size;
    }

    private static void delete(File folder) {
        File[] all = folder.listFiles();
        if (all != null) for (File f : all) delete(f);
        folder.delete();
    }

    /** Saves a file that is unpacked from a RAR. */
    private static void save(Job j, ZipIndex.Entry e, Rar.Data data) throws IOException {
        File target = j.target(e), part = j.partFile(e);
        Files.createDirectories(target.getParentFile().toPath());
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(part), 1 << 16)) {
            data.writeTo(new FilterOutputStream(out) {
                @Override
                public void write(byte[] b, int offset, int length) throws IOException {
                    out.write(b, offset, length);
                    j.unpacked.addAndGet(length);
                }
            });
        } catch (IOException | RuntimeException | OutOfMemoryError ex) {
            part.delete();
            // An older copy that a check found damaged stays marked as unfinished.
            if (target.exists()) part.createNewFile();
            throw ex;
        }
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Counts and saves the files that are unpacked from a RAR. */
    static class Saver implements Rar.Save {
        private final Job j;

        Saver(Job j) {
            this.j = j;
        }

        @Override
        public void file(Rar.Item e, Rar.Data data) throws IOException {
            j.active.add(e.name);
            try {
                save(j, e, data);
                j.done.incrementAndGet();
            } finally {
                j.active.remove(e.name);
            }
        }

        @Override
        public void failed(Rar.Item e, String why) {
            j.errors.add(shortName(e) + ": " + why);
        }
    }

    /** The contents of the .torrent file, or null for a ZIP. */
    synchronized byte[] torrentData() {
        return torrent == null ? null : torrent.data;
    }

    private void requireIdle() throws PickerException {
        Job j = job;
        if (j != null && j.running) throw new PickerException("A download or check is running. "
                + "Stop it first.");
    }

    /** @param torrentData a .torrent file, or null to find out what the link leads to */
    void open(String typed, byte[] torrentData) throws IOException {
        requireIdle();
        String url = typed.trim();
        if (torrentData != null) {
            use(new Torrent(url, torrentData));
        } else if (Torrent.isMagnet(url)) {
            use(Torrent.fromMagnet(url));
        } else {
            Remote r = null;
            WebRar w = null;
            List<ZipIndex.Entry> list = null;
            Torrent t = null;
            String[] links = url.split("\\s+");
            try {
                r = new Remote(links[0]);
                if (WebRar.isRar(r)) {
                    w = new WebRar(url, r, links);
                } else if (links.length > 1) {
                    throw new PickerException("Only a RAR can have several links.");
                } else {
                    list = ZipIndex.read(r);
                }
            } catch (LinkException e) {
                throw e;
            } catch (PickerException e) {
                if (w == null && links.length == 1 && url.matches("(?i)https?://.+")
                        && (r == null || !WebRar.isRar(r))) t = Torrent.fromLink(url);
                if (t == null) throw e;
            }
            if (t != null) use(t);
            else if (w != null) use(null, null, w, new ArrayList<>());
            else use(r, null, null, list);
        }
    }

    private void use(Torrent t) throws PickerException {
        use(null, t, null, t.entries);
    }

    private void use(Remote r, Torrent t, WebRar w, List<ZipIndex.Entry> list) throws PickerException {
        synchronized (this) {
            requireIdle();
            cleanUp(rar);
            rar = null;
            remote = r;
            torrent = t;
            web = w;
            entries = list;
            job = null;
            damaged.clear();
        }
    }

    synchronized void start(List<Integer> ids, Options options, boolean paused) throws IOException {
        requireIdle();
        List<ZipIndex.Entry> todo = new ArrayList<>();
        List<Long> temporary = new ArrayList<>();
        Set<String> paths = new HashSet<>();
        long need = 0;
        File folder = options.folder == null ? root : options.folder;
        Job j = new Job(folder, options.flat, options.wifiOnly, options.connections);
        j.paused = paused;
        j.speedLimit = options.speedLimit;
        j.share = options.share;
        // Files directly in a torrent are checked and continued by the torrent itself.
        boolean direct = torrent != null && rar == null;
        for (int id : ids) {
            ZipIndex.Entry e = entries.get(id);
            j.files++;
            if (!direct && have(j, e)) {
                j.skipped++;
            } else if (rar != null && !e.supported()) {
                j.errors.add(shortName(e) + ": " + ((Rar.Item) e).problem());
            } else if (!paths.add(j.target(e).getPath().toLowerCase(Locale.ROOT))) {
                j.errors.add(shortName(e) + ": Another chosen file has the same name.");
            } else {
                todo.add(e);
                // A torrent's unfinished files can have gaps, so their length says little.
                need += e.size - (j.target(e).isFile() && direct ? e.size
                        : rar != null ? 0 : j.partFile(e).length());
                if (e.method != 0) temporary.add(e.packed);
                j.total += e.packed;
            }
        }
        if (j.files == 0) throw new PickerException("Choose at least one file.");
        j.done.set(j.skipped);
        makeFolder(folder);
        // Compressed files need room for both forms while they are unpacked.
        temporary.sort(Collections.reverseOrder());
        for (long t : temporary.subList(0, Math.min(j.lanes, temporary.size()))) need += t;
        Rar.Opened in = rar;
        File work = in == null ? null : workFolder(j, in.volumes);
        // On the web, parts are deleted as they are used.
        if (in != null && web == null && !work.exists()) {
            for (List<Rar.Item> group : Rar.groups(in.items(), new HashSet<>(todo))) {
                for (Rar.Item e : group) need += e.packed;
            }
        }
        long free = WebRar.space.applyAsLong(folder) + (web != null ? size(work) : 0);
        if (need > free) {
            throw new PickerException(String.format(Locale.US, "Not enough space: these files need "
                    + "%.1f GB and %.1f GB is free.", need / 1e9, free / 1e9));
        }
        if (in != null) {
            if (!work.equals(in.work)) {
                cleanUp(in);
                in.work = work;
            }
            in.keep = true;
            for (ZipIndex.Entry e : todo) {
                // As below.
                if (damaged.contains(j.target(e))) j.partFile(e).createNewFile();
            }
            job = j;
            Rar.Host host = web != null ? web : torrent;
            Rar.Opened from = j.in = in;
            new Thread(() -> run(j, () -> {
                if (!todo.isEmpty()) host.download(j, from, todo);
                if (j.stop) return;
                for (ZipIndex.Entry e : todo) if (!j.partFile(e).exists()) damaged.remove(j.target(e));
                delete(from.work);
            }), "download").start();
            return;
        }
        if (torrent != null) {
            job = j;
            Torrent t = torrent;
            new Thread(() -> run(j, () -> t.download(j, todo)), "download").start();
            return;
        }
        for (ZipIndex.Entry e : todo) {
            // Marks the damaged file as unfinished, so that this also holds after a restart.
            if (damaged.contains(j.target(e))) j.partFile(e).createNewFile();
        }
        job = j;
        Remote r = remote;
        new Thread(() -> run(j, todo, e -> {
            if (!new FileDownload(j, r, e).run()) return false;
            damaged.remove(j.target(e));
            return true;
        }), "download").start();
    }

    /**
     * Compares saved files with the sizes and checksums in the ZIP. Only reads them, and needs no
     * network. Without any ids it checks every file of the ZIP that is there.
     */
    synchronized void check(List<Integer> ids, Options options) throws IOException {
        requireIdle();
        Job j = new Job(options.folder == null ? root : options.folder, options.flat, false,
                CHECKS_AT_ONCE);
        j.checking = true;
        List<ZipIndex.Entry> todo = new ArrayList<>();
        Map<ZipIndex.Entry, Integer> positions = new HashMap<>();
        boolean all = ids.isEmpty();
        for (int i = 0, n = all ? entries.size() : ids.size(); i < n; i++) {
            int id = all ? i : ids.get(i);
            ZipIndex.Entry e = entries.get(id);
            if (all && !e.supported()) continue;
            File f = j.target(e);
            if (f.isFile()) {
                j.files++;
                j.total += f.length();
                todo.add(e);
                positions.put(e, id);
            } else if (!all) {
                j.files++;
                j.missing.add(id);
            }
        }
        if (j.files == 0) {
            throw new PickerException("None of these files are in " + j.root + " yet.");
        }
        job = j;
        if (torrent != null && rar == null) {
            Torrent t = torrent;
            new Thread(() -> run(j, () -> t.check(j, todo, (e, problem) -> {
                if (problem == null) {
                    j.done.incrementAndGet();
                } else {
                    j.damaged.add(positions.get(e));
                    j.errors.add(shortName(e) + ": " + problem);
                }
            })), "check").start();
            return;
        }
        new Thread(() -> run(j, todo, e -> {
            String problem = problem(j, e);
            if (j.stop) return false;
            if (problem == null) {
                damaged.remove(j.target(e));
                return true;
            }
            damaged.add(j.target(e));
            j.damaged.add(positions.get(e));
            j.errors.add(shortName(e) + ": " + problem);
            return false;
        }), "check").start();
    }

    /** Reads a saved file. Returns what is wrong with it, or null. */
    private static String problem(Job j, ZipIndex.Entry e) throws IOException {
        File f = j.target(e);
        long length = f.length();
        if (length != e.size) {
            count(j, length);
            return wrongSize(length, e.size);
        }
        if (!e.checksum) {
            j.sizeOnly = true;
            count(j, length);
            return null;
        }
        CRC32 crc = new CRC32();
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1 << 18];
            int n;
            while (!j.stop && (n = in.read(buf)) > 0) {
                crc.update(buf, 0, n);
                count(j, n);
            }
        } catch (IOException ex) {
            throw new PickerException("Can't read it, so it wasn't checked.");
        }
        return crc.getValue() == e.crc ? null : "Damaged, its checksum doesn't match.";
    }

    static String wrongSize(long is, long shouldBe) {
        return String.format(Locale.US, "Wrong size, %,d bytes instead of %,d.", is, shouldBe);
    }

    private static void count(Job j, long n) {
        j.bytes.addAndGet(n);
        j.received.addAndGet(n);
    }

    void stop() {
        Job j = job;
        if (j != null) j.stop = true;
    }

    private boolean have(Job j, ZipIndex.Entry e) {
        try {
            File f = j.target(e);
            // With a part file beside it, it was damaged and is being replaced.
            return f.isFile() && f.length() == e.size && !damaged.contains(f)
                    && !j.partFile(e).exists();
        } catch (PickerException ex) {
            return false;
        }
    }

    private static String shortName(ZipIndex.Entry e) {
        return e.name.substring(e.name.lastIndexOf('/') + 1);
    }

    /** Handles one file. Returns whether it is now known to be good. */
    private interface Work {
        boolean on(ZipIndex.Entry e) throws IOException;
    }

    private interface Task {
        void run() throws IOException;
    }

    /** Does something with a torrent, which handles all files together. */
    private static void run(Job j, Task task) {
        try {
            task.run();
        } catch (IOException | RuntimeException e) {
            j.errors.add(e instanceof PickerException ? e.getMessage() : "Something went wrong: " + e);
        } finally {
            j.phase = null;
            j.running = false;
        }
    }

    private void run(Job j, List<ZipIndex.Entry> todo, Work work) {
        try {
            for (ZipIndex.Entry e : todo) {
                j.fileThreads.execute(() -> {
                    if (j.stop) return;
                    j.active.add(e.name);
                    try {
                        if (work.on(e)) j.done.incrementAndGet();
                    } catch (LinkException ex) {
                        synchronized (j) {
                            if (!j.stop) j.errors.add(ex.getMessage());
                            j.stop = true;
                        }
                    } catch (IOException | RuntimeException ex) {
                        j.errors.add(shortName(e) + ": " + ex.getMessage());
                    } finally {
                        j.active.remove(e.name);
                    }
                });
            }
            j.fileThreads.shutdown();
            j.fileThreads.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
        } catch (InterruptedException ex) {
            j.stop = true;
        } finally {
            j.network.shutdown();
            j.running = false;
        }
    }

    private static class FileDownload {
        final Job job;
        final Remote remote;
        final ZipIndex.Entry entry;
        final File dest, part;
        final Deque<Future<byte[]>> pending = new ArrayDeque<>();
        final AtomicLong counted = new AtomicLong();
        volatile boolean failed;

        FileDownload(Job job, Remote remote, ZipIndex.Entry entry) throws PickerException {
            this.job = job;
            this.remote = remote;
            this.entry = entry;
            dest = job.target(entry);
            part = job.partFile(entry);
        }

        /** Saves the file. Returns false if the user stopped it. */
        boolean run() throws IOException {
            if (!entry.supported()) {
                throw new PickerException("Its password or compression type isn't supported.");
            }
            File dir = dest.getParentFile();
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                throw new PickerException("Can't create its folder.");
            }
            boolean finished = false;
            try {
                finished = download() && unpack();
                return finished;
            } catch (InterruptedException e) {
                return false;
            } finally {
                if (!job.stop || finished) job.bytes.addAndGet(entry.packed - counted.get());
            }
        }

        private void count(long n) {
            counted.addAndGet(n);
            job.bytes.addAndGet(n);
        }

        /** Asks for a piece. The caller must already hold a permit, which take() gives back. */
        private void request(long start, int length) {
            pending.add(job.network.submit(() -> remote.fetch(start, length, () -> job.stop || failed,
                    () -> job.paused, n -> {
                        job.received.addAndGet(n);
                        count(n);
                        job.slowDown(n);
                    })));
        }

        /** Waits for the oldest piece. Returns null if the user stopped. */
        private byte[] take() throws IOException, InterruptedException {
            try {
                return pending.element().get();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof IOException) throw (IOException) e.getCause();
                throw new PickerException("Something went wrong: " + e.getCause());
            }
        }

        private void release() {
            pending.remove();
            job.pieces.release();
        }

        /** Fills the part file, continuing from what an earlier try saved. */
        private boolean download() throws IOException, InterruptedException {
            if (part.length() > entry.packed) part.delete();
            long saved = part.length();
            count(saved);
            if (saved == entry.packed && part.exists()) return true;
            try (OutputStream out = new FileOutputStream(part, true)) {
                // The data follows a header of unknown length. For small files both are fetched in
                // one request, with some room for the header; the rest is requested if that's short.
                long left = entry.packed - saved;
                boolean small = saved == 0 && left <= job.pieceSize();
                long guess = small ? 30 + entry.nameLength + 64 + left : 30;
                job.pieces.acquire();
                request(entry.offset, (int) Math.min(guess, remote.size() - entry.offset));
                byte[] first = take();
                if (first == null) return false;
                if (first.length < 30 || ZipIndex.wrap(first).getInt(0) != 0x04034b50) {
                    throw new PickerException("The ZIP is damaged at this file.");
                }
                int header = 30 + ZipIndex.u16(ZipIndex.wrap(first), 26)
                        + ZipIndex.u16(ZipIndex.wrap(first), 28);
                if (small && first.length > header) {
                    int n = (int) Math.min(left, first.length - header);
                    out.write(first, header, n);
                    saved += n;
                }
                release();

                long next = saved;
                while (saved < entry.packed) {
                    // Request ahead while there's room, but never wait with a piece to save.
                    while (next < entry.packed) {
                        if (pending.isEmpty()) {
                            job.pieces.acquire();
                        } else if (!job.pieces.tryAcquire(0, TimeUnit.SECONDS)) {
                            break;
                        }
                        int n = (int) Math.min(job.pieceSize(), entry.packed - next);
                        request(entry.offset + header + next, n);
                        next += n;
                    }
                    byte[] data = take();
                    if (data == null) return false;
                    out.write(data);
                    saved += data.length;
                    release();
                }
                return true;
            } finally {
                failed = true; // Ends requests that are still running after an error.
                while (!pending.isEmpty()) {
                    try {
                        take();
                    } catch (IOException ignored) {
                        // The first error is the one that gets reported.
                    }
                    release();
                }
            }
        }

        /** Checks the part file and turns it into the real file. */
        private boolean unpack() throws IOException {
            boolean stored = entry.method == 0;
            File temp = new File(part.getPath().replaceAll("part$", "tmp"));
            CRC32 crc = new CRC32();
            long size = 0;
            Inflater inflater = new Inflater(true);
            try {
                try (InputStream raw = new FileInputStream(part);
                     InputStream in = stored ? raw : new InflaterInputStream(raw, inflater, 1 << 16);
                     OutputStream out = stored ? null : new FileOutputStream(temp)) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while (size <= entry.size && (n = in.read(buf)) > 0) {
                        if (job.stop) return false;
                        crc.update(buf, 0, n);
                        size += n;
                        if (out != null) out.write(buf, 0, n);
                    }
                } catch (ZipException | EOFException e) {
                    size = -1;
                }
                if (size != entry.size || crc.getValue() != entry.crc) {
                    part.delete();
                    // An older copy that a check found damaged stays marked as unfinished.
                    if (dest.exists()) part.createNewFile();
                    throw new PickerException("It arrived damaged (checksum mismatch). Try it again.");
                }
                try {
                    Files.move((stored ? part : temp).toPath(), dest.toPath(),
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw new PickerException(
                            "Can't save it. A file with this name may already exist.");
                }
                part.delete();
                return true;
            } finally {
                inflater.end();
                temp.delete();
            }
        }
    }

    /** Maps a name from the ZIP to a path that always stays inside {@code root}. */
    static File safePath(File root, String name) throws PickerException {
        File f = root;
        for (String p : name.split("/")) {
            p = p.replaceAll("[\\x00-\\x1f:*?\"<>|]", "_").replaceAll("[. ]+$", "");
            // Windows keeps these names for devices.
            if (File.separatorChar == '\\' && p.matches("(?i)(con|prn|aux|nul|com\\d|lpt\\d)(\\..*)?")) {
                p = "_" + p;
            }
            if (!p.isEmpty()) f = new File(f, p);
        }
        if (f == root) throw new PickerException("This file has no usable name.");
        return f;
    }
}
