package io.github.spoof14.zippicker;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToLongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/** A RAR on a web server, possibly split over several links. */
class WebRar implements Rar.Host {
    /** While listing, this much is read at once, in case the next file is close. */
    private static final int BLOCK = 1 << 16;
    /** With all connections in use, this still fits in memory. */
    private static final int PIECE = 2 << 20;
    /** Downloaded parts are kept in files of this size, and deleted when all of one is used. */
    static long segmentSize = 32 << 20;
    /** How much may be downloaded before it's needed for unpacking. */
    static long window = 256 << 20;
    /** Free space to leave alone if possible. */
    static long reserve = 1L << 30;
    /** How much space is free. This and the sizes above only change in tests. */
    static ToLongFunction<File> space = File::getUsableSpace;
    private static final Pattern PART = Pattern.compile("(?i)([^?#]*\\.part)(\\d+)(\\.rar(?:[?#].*)?)");
    private static final Pattern OLD = Pattern.compile("(?i)([^?#]*\\.)rar([?#].*)?");

    /** What the user entered. */
    final String url;
    final List<ZipIndex.Entry> volumes = new ArrayList<>();
    private final List<Remote> parts = new ArrayList<>();
    /** What was read to list the files, by volume and position. Needed again to unpack them. */
    private final List<Map<Long, byte[]>> headers = new ArrayList<>();

    static boolean isRar(Remote r) {
        return new String(r.start, StandardCharsets.ISO_8859_1).startsWith("Rar!\u001a\u0007");
    }

    /**
     * @param first what the first link leads to
     * @param links all links that the user entered
     */
    WebRar(String url, Remote first, String[] links) throws IOException {
        this.url = url;
        if (links.length > 1) {
            TreeMap<Integer, Remote> sorted = new TreeMap<>();
            for (int i = 0; i < links.length; i++) {
                Remote r = i == 0 ? first : new Remote(links[i]);
                if (!isRar(r)) throw new PickerException("Link " + (i + 1) + " doesn't lead to a RAR.");
                parts.add(r);
                sorted.put(Rar.number(r.name), r);
            }
            // Otherwise the names don't tell, and the order in which they were entered counts.
            if (sorted.size() == links.length) {
                parts.clear();
                parts.addAll(sorted.values());
            }
        } else {
            findParts(first);
        }
        CRC32 id = new CRC32();
        for (Remote r : parts) id.update((r.size() + " ").getBytes(StandardCharsets.US_ASCII));
        for (Remote r : parts) {
            ZipIndex.Entry e = new ZipIndex.Entry();
            e.name = r.name;
            e.size = r.size();
            e.crc = id.getValue(); // Tells apart the folders of RARs with the same name.
            volumes.add(e);
            headers.add(new ConcurrentHashMap<>());
        }
    }

    /**
     * Which part of a split RAR this is, counting from 0. Returns -1 if it isn't split, and -2 if it
     * is but doesn't say which part.
     */
    static int part(byte[] start) {
        try {
            ByteBuffer b = ByteBuffer.wrap(start);
            if (start[6] == 0) { // Up to RAR 4: a checksum, a type and flags.
                return start[9] == 0x73 && (start[10] & 1) != 0 ? -2 : -1;
            }
            b.position(12); // After the signature and a checksum.
            number(b); // The size.
            if (number(b) != 1) return -1; // Encrypted, or damaged.
            if ((number(b) & 1) != 0) number(b); // The size of extra data.
            long flags = number(b);
            return (flags & 1) == 0 ? -1 : (flags & 2) == 0 ? 0 : (int) number(b);
        } catch (BufferUnderflowException | IndexOutOfBoundsException | IllegalArgumentException e) {
            return -1;
        }
    }

    /** Reads a number in 7 bits per byte. */
    private static long number(ByteBuffer b) {
        long n = 0;
        for (int shift = 0, next = 0x80; (next & 0x80) != 0; shift += 7) {
            next = b.get();
            n |= (long) (next & 0x7f) << shift;
        }
        return n;
    }

    /** Tries the links that the other parts would have, if there are any. */
    private void findParts(Remote given) throws IOException {
        if (part(given.start) == -1) {
            parts.add(given);
            return;
        }
        Matcher m = PART.matcher(given.url), old = OLD.matcher(given.url);
        if (m.matches() && m.group(2).length() < 7) {
            int number = Integer.parseInt(m.group(2)), digits = m.group(2).length();
            for (int i = 1; ; i++) {
                String link = m.group(1) + String.format("%0" + digits + "d", i) + m.group(3);
                Remote r = i == number ? given : find(link, given, i - 1);
                if (r == null && i < number) {
                    throw new PickerException("Couldn't find part " + i + " of this RAR. Enter the links "
                            + "to all parts, with a space between them.");
                }
                if (r == null) return;
                parts.add(r);
            }
        }
        parts.add(given);
        if (!old.matches()) return;
        String rest = old.group(2) == null ? "" : old.group(2);
        for (int i = 0; i < 900; i++) {
            Remote r = find(old.group(1) + (char) ('r' + i / 100) + String.format("%02d", i % 100) + rest, given, i + 1);
            if (r == null) return;
            parts.add(r);
        }
    }

    /**
     * Returns null if a part of the same RAR isn't at this link. Many sites ignore the name in a link,
     * and send the file that was given once more.
     */
    private static Remote find(String link, Remote given, int number) throws IOException {
        for (int tries = 0; ; tries++) {
            try {
                Remote r = new Remote(link);
                if (!isRar(r) || r.size() == given.size() && Arrays.equals(r.start, given.start)) return null;
                int part = part(r.start);
                return part == -2 || part == number ? r : null;
            } catch (PickerException e) {
                return null;
            } catch (IOException e) {
                if (tries == 2) return null;
            }
        }
    }

    private static byte[] fetch(Picker.Job j, Remote r, long at, int length) throws IOException {
        byte[] data = r.fetch(at, length, () -> j.stop || j.stopFinding, () -> j.paused, n -> {
            j.received.addAndGet(n);
            j.slowDown(n);
        });
        if (data == null) throw new PickerException("Stopped.");
        return data;
    }

    @Override
    public void look(Picker.Job j, Rar.Opened in) throws IOException {
        try {
            list(j, in, () -> { });
        } catch (IOException e) {
            if (!j.stop) throw e;
        }
    }

    private void list(Picker.Job j, Rar.Opened in, Runnable found) throws IOException {
        Rar.list(new Rar.Source() {
            private byte[] block = {};
            private int volume;
            private long start;

            @Override
            public int volumes() {
                return parts.size();
            }

            @Override
            public long size(int volume) {
                return parts.get(volume).size();
            }

            @Override
            public void read(int v, long at, byte[] buf, int offset, int length) throws IOException {
                byte[] known = headers.get(v).get(at);
                if (known != null && known.length >= length) { // From a search that was stopped.
                    System.arraycopy(known, 0, buf, offset, length);
                    return;
                }
                if (v != volume || at < start || at + length > start + block.length) {
                    block = fetch(j, parts.get(v), at,
                            (int) Math.min(Math.max(length, BLOCK), size(v) - at));
                    volume = v;
                    start = at;
                }
                System.arraycopy(block, (int) (at - start), buf, offset, length);
                byte[] copy = new byte[length];
                System.arraycopy(buf, offset, copy, 0, length);
                headers.get(v).merge(at, copy, (a, b) -> a.length > b.length ? a : b);
            }
        }, in, found);
    }

    @Override
    public void download(Picker.Job j, Rar.Opened in, List<ZipIndex.Entry> todo) throws IOException {
        Set<ZipIndex.Entry> wanted = new HashSet<>(todo);
        try (Download d = new Download(j, in)) {
            for (List<Rar.Item> group : Rar.groups(in.items(), wanted)) {
                for (Rar.Item e : group) d.add(e, wanted.contains(e));
            }
            d.last();
            d.run();
        } catch (InterruptedException e) {
            j.stop = true;
        }
    }

    /** Decides about one file. Returns whether to save it, or null if that isn't possible. */
    interface Choice {
        Boolean of(Rar.Item e);
    }

    /** Saves all files. Starts with the first while it still looks for the rest. */
    void downloadAll(Picker.Job j, Rar.Opened in, Choice choice) throws IOException {
        IOException[] failure = new IOException[1];
        j.total = in.size();
        try (Download d = new Download(j, in)) {
            Runnable found = new Runnable() {
                private int next;

                @Override
                public void run() {
                    List<Rar.Item> items = in.items();
                    for (; next < items.size() && d.failure == null; next++) {
                        Rar.Item e = items.get(next);
                        Boolean save = choice.of(e);
                        if (save != null && (save || needed(items, next))) d.add(e, save);
                    }
                }

                /** Whether a file that is already there is needed for one that isn't. */
                private boolean needed(List<Rar.Item> items, int i) {
                    while (++i < items.size() && items.get(i).solid) {
                        if (Boolean.TRUE.equals(choice.of(items.get(i)))) return true;
                    }
                    return i == items.size() && !in.complete();
                }
            };
            Thread finder = new Thread(() -> {
                try {
                    if (!in.complete()) list(j, in, found);
                    found.run();
                } catch (IOException e) {
                    failure[0] = e;
                } catch (RuntimeException e) {
                    failure[0] = new PickerException("Something went wrong: " + e);
                } finally {
                    d.last();
                }
            }, "find");
            finder.start();
            try {
                d.run();
            } finally {
                j.stopFinding = true; // Finished already, unless something went wrong.
                finder.join();
            }
            // What was found before the search failed has been saved by now.
            if (failure[0] != null && !j.stop) throw failure[0];
        } catch (InterruptedException e) {
            j.stop = true;
        }
    }

    /** Parts of a file, as start and end. */
    private static class Ranges {
        private final TreeMap<Long, Long> all = new TreeMap<>();

        synchronized void add(long start, long end) {
            if (start >= end) return;
            Map.Entry<Long, Long> e = all.floorEntry(end);
            while (e != null && e.getValue() >= start) {
                start = Math.min(start, e.getKey());
                end = Math.max(end, e.getValue());
                all.remove(e.getKey());
                e = all.floorEntry(end);
            }
            all.put(start, end);
        }

        synchronized boolean covers(long start, long end) {
            Map.Entry<Long, Long> e = all.floorEntry(start);
            return start >= end || e != null && e.getValue() >= end;
        }

        /** The parts of a range that aren't in here. */
        synchronized List<long[]> missing(long start, long end) {
            List<long[]> missing = new ArrayList<>();
            while (start < end) {
                Map.Entry<Long, Long> e = all.floorEntry(start);
                if (e != null && e.getValue() > start) {
                    start = e.getValue();
                    continue;
                }
                Long next = all.higherKey(start);
                long stop = next == null ? end : Math.min(next, end);
                missing.add(new long[]{start, stop});
                start = stop;
            }
            return missing;
        }
    }

    /**
     * Fetches the needed parts into the work folder, and passes them on in order. There, each volume
     * is a row of files that hold a segment each, so that used ones can be deleted. A list beside
     * them says what has arrived, so that a later download can continue.
     */
    private class Download implements Rar.Source, Rar.Feed, AutoCloseable {
        private final Picker.Job j;
        private final Rar.Opened in;
        private final List<Ranges> have = new ArrayList<>(), planned = new ArrayList<>();
        /** The open segments, by volume and number. See key(). */
        private final TreeMap<Long, FileChannel> segments = new TreeMap<>();
        private final RandomAccessFile list;
        private final LinkedBlockingQueue<Step> steps = new LinkedBlockingQueue<>();
        /** The one being unpacked. */
        private Step now;
        /** Everything planned before the end of the current file, and what was read of it. */
        private volatile long used;
        private long plannedBytes, unsaved;
        /** The most that has to be kept until a file, or a solid block of them, is unpacked. */
        private long block, largest;
        /** About how much is in the work folder. */
        private final AtomicLong stored = new AtomicLong();
        /** Segments below this are deleted. */
        private volatile long released;
        private int left;
        private boolean all;
        /** Whether to delete segments while a file still needs them, because there's little space. */
        private volatile boolean tight;
        volatile IOException failure;

        private class Step {
            final Rar.Item e;
            final boolean save;
            /** How much is planned up to the end of this file. */
            final long end;

            Step(Rar.Item e, boolean save, long end) {
                this.e = e;
                this.save = save;
                this.end = end;
            }
        }

        Download(Picker.Job j, Rar.Opened in) throws IOException {
            this.j = j;
            this.in = in;
            Files.createDirectories(in.work.toPath());
            for (int i = 0; i < parts.size(); i++) {
                have.add(new Ranges());
                planned.add(new Ranges());
                // From version 1.0.26, which kept each volume in one file.
                new File(in.work, i + 1 + ".rar").delete();
            }
            list = new RandomAccessFile(new File(in.work, "list"), "rw");
            // Three numbers each. The app may have been ended while it wrote the last.
            long whole = list.length() / 24 * 24;
            list.setLength(whole);
            Map<Long, Long> lengths = new HashMap<>();
            List<long[]> valid = new ArrayList<>();
            for (long i = 0; i < whole; i += 24) {
                int volume = (int) list.readLong();
                long start = list.readLong(), end = list.readLong(), key = key(volume, start);
                long length = lengths.computeIfAbsent(key, k -> file(k).length());
                if (volume < parts.size() && end - start / segmentSize * segmentSize <= length) {
                    have.get(volume).add(start, end);
                    valid.add(new long[]{volume, start, end});
                }
            }
            // Forgets deleted segments. If they come back, it's with other parts.
            list.setLength(0);
            list.seek(0);
            for (long[] piece : valid) note(piece);
        }

        private void note(long[] piece) throws IOException {
            ByteBuffer line = ByteBuffer.allocate(24);
            for (long number : piece) line.putLong(number);
            synchronized (list) {
                list.write(line.array());
            }
        }

        private long key(int volume, long at) {
            return (long) volume << 32 | at / segmentSize;
        }

        private File file(long key) {
            return new File(in.work, (key >> 32) + 1 + "-" + (int) key);
        }

        /** The file with a segment, or null if it's deleted. */
        private FileChannel segment(long key) throws IOException {
            synchronized (segments) {
                if (key < released) return null;
                FileChannel f = segments.get(key);
                if (f == null) {
                    f = FileChannel.open(file(key).toPath(), StandardOpenOption.CREATE,
                            StandardOpenOption.READ, StandardOpenOption.WRITE);
                    segments.put(key, f);
                    stored.addAndGet(f.size());
                }
                return f;
            }
        }

        /** Deletes everything before a position, which isn't needed any more. */
        private void release(int volume, long at) throws IOException {
            long key = key(volume, at);
            if (key <= released) return;
            synchronized (segments) {
                released = key;
                while (!segments.isEmpty() && segments.firstKey() < key) {
                    Map.Entry<Long, FileChannel> e = segments.pollFirstEntry();
                    stored.addAndGet(-e.getValue().size());
                    e.getValue().close();
                    file(e.getKey()).delete();
                }
            }
        }

        /** Plans the next file. Its parts are fetched in this order too. */
        synchronized void add(Rar.Item e, boolean save) {
            if (failure != null) return;
            if (save) unsaved += e.size;
            block = e.solid ? block + e.packed : e.packed;
            largest = Math.max(largest, block);
            for (long[] range : e.ranges) {
                int volume = (int) range[0];
                for (long[] r : planned.get(volume).missing(range[1], range[2])) {
                    long before = plannedBytes - r[0];
                    plannedBytes += r[1] - r[0];
                    planned.get(volume).add(r[0], r[1]);
                    j.bytes.addAndGet(r[1] - r[0]);
                    for (long[] gap : have.get(volume).missing(r[0], r[1])) {
                        j.bytes.addAndGet(gap[0] - gap[1]);
                        for (long at = gap[0], end; at < gap[1]; at = end) {
                            end = Math.min(gap[1], Math.min(at + PIECE, (at / segmentSize + 1) * segmentSize));
                            long[] piece = {volume, at, end};
                            long order = before + at;
                            left++;
                            j.network.execute(() -> get(piece, order));
                        }
                    }
                    // Opens what an earlier download left, so that it's deleted once it's used.
                    for (long at = r[0]; at < r[1]; at = (at / segmentSize + 1) * segmentSize) {
                        try {
                            if (file(key(volume, at)).exists()) segment(key(volume, at));
                        } catch (IOException ex) {
                            fail(ex);
                        }
                    }
                }
            }
            steps.add(new Step(e, save, plannedBytes));
            j.total = Math.max(j.total, plannedBytes);
            checkSpace();
        }

        /** Says that no more files follow. */
        synchronized void last() {
            all = true;
            j.total = plannedBytes;
            steps.add(new Step(null, false, plannedBytes));
            if (left == 0) j.phase = "Unpacking";
            checkSpace();
        }

        /** Makes do with less space if needed, and gives up early if even that won't be enough. */
        private synchronized void checkSpace() {
            long free = space.applyAsLong(in.work) + Math.max(0, stored.get()), need = unsaved - j.unpacked.get();
            long ahead = Math.min(plannedBytes - used, window);
            if (!tight && need + ahead + largest + reserve > free) tight = true;
            if (need + ahead > free) {
                fail(new PickerException(String.format(Locale.US, "Not enough space: the files%s need "
                                + "%.1f GB more, and %.1f GB is free.", all ? "" : " found so far",
                        (need + ahead) / 1e9, free / 1e9)));
            }
            j.note = !tight ? null : "There isn't enough space to keep what is already used. If you stop, "
                    + (now != null && now.e != null && now.e.solid ? "the download starts over."
                    : "the current file starts over.");
        }

        private void fail(Exception e) {
            synchronized (list) {
                if (failure == null) failure = e instanceof PickerException ? (PickerException) e
                        : new PickerException("Can't continue: " + e.getMessage());
            }
        }

        void run() throws IOException, InterruptedException {
            Rar.unpack(this, this, () -> j.stop || failure != null, new Picker.Saver(j));
            if (failure != null && !j.stop) throw failure;
        }

        @Override
        public Rar.Item next() throws IOException, InterruptedException {
            if (now != null) used = now.end;
            Step step;
            do {
                if (j.stop || failure != null) return null;
                step = steps.poll(200, TimeUnit.MILLISECONDS);
            } while (step == null);
            now = step;
            if (step.e == null) return null;
            // Nothing before a file is needed for it, unless it's solid.
            if (!step.e.solid) release(step.e.volume, step.e.header);
            checkSpace();
            return step.e;
        }

        @Override
        public boolean wanted() {
            return now.save;
        }

        /** Fetches one piece, but not long before it's needed. */
        private void get(long[] piece, long order) {
            try {
                while (order - used > window) {
                    if (j.stop || failure != null) return;
                    Thread.sleep(100);
                }
                if (j.stop || failure != null) return;
                int volume = (int) piece[0];
                byte[] data = parts.get(volume).fetch(piece[1], (int) (piece[2] - piece[1]),
                        () -> j.stop || failure != null, () -> j.paused, n -> {
                            j.received.addAndGet(n);
                            j.bytes.addAndGet(n);
                            j.slowDown(n);
                        });
                if (data == null) return;
                FileChannel file = segment(key(volume, piece[1]));
                if (file != null) {
                    ByteBuffer b = ByteBuffer.wrap(data);
                    for (long at = piece[1] % segmentSize; b.hasRemaining(); ) at += file.write(b, at);
                    stored.addAndGet(data.length);
                    note(piece);
                }
                have.get(volume).add(piece[1], piece[2]);
                synchronized (this) {
                    if (--left == 0 && all) j.phase = "Unpacking";
                }
            } catch (ClosedChannelException e) {
                // Its file couldn't be unpacked, so the segment was already deleted.
                have.get((int) piece[0]).add(piece[1], piece[2]);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                fail(e);
            }
        }

        @Override
        public int volumes() {
            return parts.size();
        }

        @Override
        public long size(int volume) {
            return in.known(volume);
        }

        @Override
        public void read(int volume, long at, byte[] buf, int offset, int length) throws IOException {
            byte[] known = headers.get(volume).get(at);
            if (known != null && known.length >= length) {
                System.arraycopy(known, 0, buf, offset, length);
                return;
            }
            if (!planned.get(volume).covers(at, at + length) || key(volume, at) < released) {
                System.arraycopy(fetch(j, parts.get(volume), at, length), 0, buf, offset, length);
                return;
            }
            while (!have.get(volume).covers(at, at + length)) {
                if (j.stop) throw new PickerException("Stopped.");
                if (failure != null) throw failure;
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new PickerException("Stopped.");
                }
            }
            if (j.stop) throw new PickerException("Stopped.");
            for (int done = 0; done < length; ) {
                long from = at + done;
                int n = (int) Math.min(length - done, segmentSize - from % segmentSize);
                ByteBuffer b = ByteBuffer.wrap(buf, offset + done, n);
                FileChannel file = segment(key(volume, from));
                for (long pos = from % segmentSize; b.hasRemaining(); ) {
                    int got = file == null ? -1 : file.read(b, pos);
                    if (got < 0) throw new PickerException("A file in the .part folder is gone.");
                    pos += got;
                }
                done += n;
            }
            used = Math.min(used + length, now.end);
            if (tight) release(volume, at + length);
        }

        /** Waits for the connections to end, so that nothing writes to the folder any more. */
        @Override
        public void close() throws IOException, InterruptedException {
            j.network.shutdown();
            j.network.awaitTermination(1, TimeUnit.MINUTES);
            synchronized (segments) {
                for (FileChannel f : segments.values()) f.close();
            }
            list.close();
        }
    }
}
