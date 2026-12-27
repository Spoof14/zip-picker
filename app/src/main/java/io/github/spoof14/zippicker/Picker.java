package io.github.spoof14.zippicker;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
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

/** The opened ZIP and the current download. Has no Android code, so it runs in plain unit tests. */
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
    }

    /** Progress of one download. Written by its worker thread, read by the screen. */
    static class Job {
        final long began = System.nanoTime();
        final List<String> errors = new CopyOnWriteArrayList<>();
        final File root;
        final boolean flat;
        volatile boolean wifiOnly;
        volatile long speedLimit;
        private long nextRead = System.nanoTime();
        int files, skipped;
        long total;
        /** Paused is set from outside, while wifiOnly is on and there is no Wi-Fi. */
        volatile boolean running = true, stop, paused;
        final Set<String> active = ConcurrentHashMap.newKeySet();
        final AtomicInteger done = new AtomicInteger();
        /** Progress towards total, and the part of it that came over the network this time. */
        final AtomicLong bytes = new AtomicLong(), received = new AtomicLong();

        /** How many files and connections run at once. Can change during the download. */
        private int lanes;
        private final ThreadPoolExecutor fileThreads, network;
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
        private void slowDown(int bytes) {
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
    private Remote remote;
    private List<ZipIndex.Entry> entries;
    private volatile Job job;

    Picker(File root) {
        this.root = root;
    }

    Job job() {
        return job;
    }

    synchronized List<ZipIndex.Entry> entries() {
        return entries;
    }

    synchronized String url() {
        return remote.url;
    }

    synchronized long zipSize() {
        return remote.size();
    }

    private void requireIdle() throws PickerException {
        Job j = job;
        if (j != null && j.running) throw new PickerException("A download is running. Stop it first.");
    }

    void open(String url) throws IOException {
        requireIdle();
        Remote r = new Remote(url.trim());
        List<ZipIndex.Entry> list = ZipIndex.read(r);
        synchronized (this) {
            requireIdle();
            remote = r;
            entries = list;
            job = null;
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
        for (int id : ids) {
            ZipIndex.Entry e = entries.get(id);
            j.files++;
            if (have(j, e)) {
                j.skipped++;
            } else if (!paths.add(j.target(e).getPath().toLowerCase(Locale.ROOT))) {
                j.errors.add(shortName(e) + ": Another chosen file has the same name.");
            } else {
                todo.add(e);
                need += e.size - j.partFile(e).length();
                if (e.method != 0) temporary.add(e.packed);
                j.total += e.packed;
            }
        }
        if (j.files == 0) throw new PickerException("Choose at least one file.");
        j.done.set(j.skipped);
        if (!folder.isDirectory() && !folder.mkdirs()) {
            throw new PickerException("Can't create the folder " + folder + ". Choose another one "
                    + "in Settings.");
        }
        // Compressed files need room for both forms while they are unpacked.
        temporary.sort(Collections.reverseOrder());
        for (long t : temporary.subList(0, Math.min(j.lanes, temporary.size()))) need += t;
        long free = folder.getUsableSpace();
        if (need > free) {
            throw new PickerException(String.format(Locale.US, "Not enough space: these files need "
                    + "%.1f GB and %.1f GB is free.", need / 1e9, free / 1e9));
        }
        job = j;
        Remote r = remote;
        new Thread(() -> run(j, r, todo), "download").start();
    }

    void stop() {
        Job j = job;
        if (j != null) j.stop = true;
    }

    private boolean have(Job j, ZipIndex.Entry e) {
        try {
            File f = j.target(e);
            return f.isFile() && f.length() == e.size;
        } catch (PickerException ex) {
            return false;
        }
    }

    private static String shortName(ZipIndex.Entry e) {
        return e.name.substring(e.name.lastIndexOf('/') + 1);
    }

    private void run(Job j, Remote r, List<ZipIndex.Entry> todo) {
        try {
            for (ZipIndex.Entry e : todo) {
                j.fileThreads.execute(() -> {
                    if (j.stop) return;
                    j.active.add(e.name);
                    try {
                        if (new FileDownload(j, r, e).run()) j.done.incrementAndGet();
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
