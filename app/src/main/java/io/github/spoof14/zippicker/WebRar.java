package io.github.spoof14.zippicker;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/** A RAR on a web server, possibly split over several links. */
class WebRar implements Rar.Host {
    /** While listing, this much is read at once, in case the next file is close. */
    private static final int BLOCK = 1 << 16;
    /** With all connections in use, this still fits in memory. */
    private static final int PIECE = 2 << 20;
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
            headers.add(new HashMap<>());
        }
    }

    /** Tries the links that the other parts would have. */
    private void findParts(Remote given) throws IOException {
        Matcher m = PART.matcher(given.url), old = OLD.matcher(given.url);
        if (m.matches() && m.group(2).length() < 7) {
            int number = Integer.parseInt(m.group(2)), digits = m.group(2).length();
            for (int i = 1; ; i++) {
                String link = m.group(1) + String.format("%0" + digits + "d", i) + m.group(3);
                Remote r = i == number ? given : find(link);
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
            Remote r = find(old.group(1) + (char) ('r' + i / 100) + String.format("%02d", i % 100) + rest);
            if (r == null) return;
            parts.add(r);
        }
    }

    /** Returns null if there is no RAR at this link. */
    private static Remote find(String link) throws IOException {
        for (int tries = 0; ; tries++) {
            try {
                Remote r = new Remote(link);
                return isRar(r) ? r : null;
            } catch (PickerException e) {
                return null;
            } catch (IOException e) {
                if (tries == 2) return null;
            }
        }
    }

    private static byte[] fetch(Picker.Job j, Remote r, long at, int length) throws IOException {
        byte[] data = r.fetch(at, length, () -> j.stop, () -> j.paused, n -> {
            j.received.addAndGet(n);
            j.slowDown(n);
        });
        if (data == null) throw new PickerException("Stopped.");
        return data;
    }

    @Override
    public void look(Picker.Job j, Rar.Opened in) throws IOException {
        try {
            List<Rar.Item> items = Rar.list(new Rar.Source() {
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
            });
            if (!j.stop) in.items = items;
        } catch (IOException e) {
            if (!j.stop) throw e;
        }
    }

    @Override
    public void download(Picker.Job j, Rar.Opened in, List<ZipIndex.Entry> todo) throws IOException {
        Files.createDirectories(in.work.toPath());
        Set<ZipIndex.Entry> wanted = new HashSet<>(todo);
        List<List<Rar.Item>> groups = Rar.groups(in.items, wanted);
        try (Download d = new Download(j, in.work)) {
            for (List<Rar.Item> group : groups) {
                for (Rar.Item e : group) for (long[] r : e.ranges) d.need((int) r[0], r[1], r[2]);
            }
            d.start();
            Rar.unpack(d, groups, wanted, d::ready, () -> j.stop || d.failure != null, new Picker.Saver(j));
            if (d.failure != null && !j.stop) throw d.failure;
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
     * Fetches the needed parts into the work folder, where each volume is a file with gaps. A list
     * beside them says what has arrived, so that a later download can continue.
     */
    private class Download implements Rar.Source, AutoCloseable {
        private final Picker.Job j;
        private final List<Ranges> have = new ArrayList<>(), planned = new ArrayList<>();
        private final List<long[]> pieces = new ArrayList<>();
        private final List<FileChannel> files = new ArrayList<>();
        private final RandomAccessFile list;
        private long left;
        volatile IOException failure;

        Download(Picker.Job j, File work) throws IOException {
            this.j = j;
            list = new RandomAccessFile(new File(work, "arrived"), "rw");
            for (int i = 0; i < parts.size(); i++) {
                files.add(FileChannel.open(new File(work, i + 1 + ".rar").toPath(),
                        StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE));
                have.add(new Ranges());
                planned.add(new Ranges());
            }
            // Three numbers each. The app may have been ended while it wrote the last.
            long whole = list.length() / 24 * 24;
            list.setLength(whole);
            while (list.getFilePointer() < whole) {
                int volume = (int) list.readLong();
                long start = list.readLong(), end = list.readLong();
                if (volume < files.size() && end <= files.get(volume).size()) {
                    have.get(volume).add(start, end);
                }
            }
            j.total = 0;
        }

        void need(int volume, long start, long end) {
            for (long[] r : planned.get(volume).missing(start, end)) {
                j.total += r[1] - r[0];
                j.bytes.addAndGet(r[1] - r[0]);
                for (long[] gap : have.get(volume).missing(r[0], r[1])) {
                    j.bytes.addAndGet(gap[0] - gap[1]);
                    for (long at = gap[0]; at < gap[1]; at += PIECE) {
                        pieces.add(new long[]{volume, at, Math.min(at + PIECE, gap[1])});
                    }
                }
            }
            planned.get(volume).add(start, end);
        }

        void start() {
            left = pieces.size();
            if (left == 0) j.phase = "Unpacking";
            for (long[] piece : pieces) j.network.execute(() -> get(piece));
        }

        private void get(long[] piece) {
            if (j.stop || failure != null) return;
            try {
                int volume = (int) piece[0];
                byte[] data = parts.get(volume).fetch(piece[1], (int) (piece[2] - piece[1]),
                        () -> j.stop || failure != null, () -> j.paused, n -> {
                            j.received.addAndGet(n);
                            j.bytes.addAndGet(n);
                            j.slowDown(n);
                        });
                if (data == null) return;
                write(files.get(volume), piece[1], data);
                synchronized (list) {
                    ByteBuffer line = ByteBuffer.allocate(24);
                    for (long number : piece) line.putLong(number);
                    list.write(line.array());
                    have.get(volume).add(piece[1], piece[2]);
                    if (--left == 0) j.phase = "Unpacking";
                }
            } catch (IOException | RuntimeException e) {
                synchronized (list) {
                    if (failure != null) return;
                    failure = e instanceof PickerException ? (PickerException) e
                            : new PickerException("Can't continue: " + e.getMessage());
                }
            }
        }

        private void write(FileChannel file, long at, byte[] data) throws IOException {
            ByteBuffer b = ByteBuffer.wrap(data);
            while (b.hasRemaining()) at += file.write(b, at);
        }

        boolean ready(Rar.Item e) {
            for (long[] r : e.ranges) if (!have.get((int) r[0]).covers(r[1], r[2])) return false;
            return true;
        }

        @Override
        public int volumes() {
            return parts.size();
        }

        @Override
        public long size(int volume) {
            return parts.get(volume).size();
        }

        @Override
        public void read(int volume, long at, byte[] buf, int offset, int length) throws IOException {
            byte[] known = headers.get(volume).get(at);
            if (known != null && known.length >= length) {
                System.arraycopy(known, 0, buf, offset, length);
                return;
            }
            if (!planned.get(volume).covers(at, at + length)) {
                System.arraycopy(fetch(j, parts.get(volume), at, length), 0, buf, offset, length);
                return;
            }
            while (!have.get(volume).covers(at, at + length)) {
                if (j.stop) throw new PickerException("Stopped.");
                if (failure != null) throw failure;
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new PickerException("Stopped.");
                }
            }
            if (j.stop) throw new PickerException("Stopped.");
            ByteBuffer b = ByteBuffer.wrap(buf, offset, length);
            while (b.hasRemaining()) {
                int n = files.get(volume).read(b, at);
                if (n < 0) throw new PickerException("A file in the .part folder is gone.");
                at += n;
            }
        }

        /** Waits for the connections to end, so that nothing writes to the folder any more. */
        @Override
        public void close() throws IOException, InterruptedException {
            j.network.shutdown();
            j.network.awaitTermination(1, TimeUnit.MINUTES);
            for (FileChannel f : files) f.close();
            list.close();
        }
    }
}
