package io.github.spoof14.zippicker;

import com.github.junrar.Archive;
import com.github.junrar.ArchiveOptions;
import com.github.junrar.exception.CrcErrorException;
import com.github.junrar.exception.RarException;
import com.github.junrar.exception.UnsupportedRarEncryptedException;
import com.github.junrar.exception.WrongPasswordException;
import com.github.junrar.io.SeekableReadOnlyByteChannel;
import com.github.junrar.rarfile.FileHeader;
import com.github.junrar.volume.Volume;
import com.github.junrar.volume.VolumeManager;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * Lists and unpacks the files in a RAR that is still being downloaded, reading only the parts it
 * needs. A RAR can be split over several files, called volumes here.
 */
class Rar {
    /** Where the RAR's data comes from. */
    interface Source {
        int volumes();

        long size(int volume);

        /** Waits for the data if it isn't there yet. */
        void read(int volume, long at, byte[] buf, int offset, int length) throws IOException;
    }

    /** What can open RARs: a torrent or a web server. */
    interface Host {
        /** Finds out which files are in a RAR, reading only what tells about them. */
        void look(Picker.Job j, Opened in) throws IOException;

        /** Downloads the parts of a RAR that some of its files need, and unpacks these files. */
        void download(Picker.Job j, Opened in, List<ZipIndex.Entry> todo) throws IOException;
    }

    /** An opened RAR. */
    static class Opened {
        final String name;
        final List<ZipIndex.Entry> volumes;
        /** Holds the needed parts of the RAR until its files are unpacked. */
        final File work;
        List<Item> items;
        /** In a torrent, for each volume, the pieces that were needed to list its files. */
        final List<Set<Integer>> seen = new ArrayList<>();
        /** Whether the folder is needed later, to continue a download. */
        volatile boolean keep;

        Opened(List<ZipIndex.Entry> volumes, File work) {
            this.volumes = volumes;
            this.work = work;
            name = volumes.get(0).name;
            keep = work.exists();
            for (int i = 0; i < volumes.size(); i++) seen.add(new TreeSet<>());
        }

        /** The same RAR, with its needed parts in another folder. */
        Opened movedTo(File folder) {
            Opened in = new Opened(volumes, folder);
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

    static class Item extends ZipIndex.Entry {
        /** Where the file's description is. */
        int volume;
        long header;
        /** Its compressed data, as volume, start and end. More than one if it's split. */
        final List<long[]> ranges = new ArrayList<>();
        /** Can only be unpacked right after the file before it. */
        boolean solid;
        /** Continues in the next volume. */
        private boolean unfinished;
        /** Why it can't be unpacked, or null. */
        private String problem;

        @Override
        boolean supported() {
            return problem == null && !unfinished;
        }

        String problem() {
            return problem != null ? problem : "Part of it is in another RAR that's missing.";
        }
    }

    interface Data {
        void writeTo(OutputStream out) throws IOException;
    }

    interface Save {
        void file(Item e, Data data) throws IOException;

        void failed(Item e, String why);
    }

    private static final Pattern PART = Pattern.compile("(?i)(.*\\.part)(\\d+)\\.rar");
    private static final Pattern OLD = Pattern.compile("(?i)(.*)\\.(?:rar|([r-z])(\\d\\d))");

    /** The set that a name belongs to, or null if it isn't a RAR. */
    private static String set(String name) {
        Matcher m = PART.matcher(name);
        if (m.matches()) return m.group(1).toLowerCase(Locale.ROOT);
        m = OLD.matcher(name);
        return m.matches() ? m.group(1).toLowerCase(Locale.ROOT) + "/" : null;
    }

    static int number(String name) {
        Matcher m = PART.matcher(name);
        if (m.matches()) return m.group(2).length() > 6 ? -1 : Integer.parseInt(m.group(2)) - 1;
        m = OLD.matcher(name);
        if (!m.matches() || m.group(2) == null) return 0;
        return 1 + (Character.toLowerCase(m.group(2).charAt(0)) - 'r') * 100 + Integer.parseInt(m.group(3));
    }

    /** Finds the RARs among some files: the first volume of each, with all of its volumes in order. */
    static Map<ZipIndex.Entry, List<ZipIndex.Entry>> find(List<ZipIndex.Entry> entries) {
        Map<String, Map<Integer, ZipIndex.Entry>> sets = new HashMap<>();
        for (ZipIndex.Entry e : entries) {
            String set = set(e.name);
            if (set != null) sets.computeIfAbsent(set, k -> new HashMap<>()).put(number(e.name), e);
        }
        Map<ZipIndex.Entry, List<ZipIndex.Entry>> found = new HashMap<>();
        for (Map<Integer, ZipIndex.Entry> set : sets.values()) {
            List<ZipIndex.Entry> volumes = new ArrayList<>();
            for (int i = 0; set.containsKey(i); i++) volumes.add(set.get(i));
            if (!volumes.isEmpty()) found.put(volumes.get(0), volumes);
        }
        return found;
    }

    /** One volume as the RAR library wants it. */
    private static class Part implements Volume, SeekableReadOnlyByteChannel {
        final Archive archive;
        final Source source;
        final int number;
        private long at;

        Part(Archive archive, Source source, int number) {
            this.archive = archive;
            this.source = source;
            this.number = number;
        }

        @Override
        public SeekableReadOnlyByteChannel getChannel() {
            return new Part(archive, source, number);
        }

        @Override
        public long getLength() {
            return source.size(number);
        }

        @Override
        public Archive getArchive() {
            return archive;
        }

        @Override
        public long getPosition() {
            return at;
        }

        @Override
        public void setPosition(long position) {
            at = position;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == 1 ? one[0] & 0xff : -1;
        }

        @Override
        public int read(byte[] buf, int offset, int length) throws IOException {
            int n = (int) Math.min(length, getLength() - at);
            if (n <= 0) return length == 0 ? 0 : -1;
            source.read(number, at, buf, offset, n);
            at += n;
            return n;
        }

        @Override
        public int readFully(byte[] buf, int count) throws IOException {
            return Math.max(0, read(buf, 0, count));
        }

        @Override
        public void close() {
            // The source is closed by its owner.
        }
    }

    /** Remembers why reading failed, because the RAR library reports that as a damaged RAR. */
    private static class Reader implements Source {
        final Source source;
        IOException failure;

        Reader(Source source) {
            this.source = source;
        }

        @Override
        public int volumes() {
            return source.volumes();
        }

        @Override
        public long size(int volume) {
            return source.size(volume);
        }

        @Override
        public void read(int volume, long at, byte[] buf, int offset, int length) throws IOException {
            try {
                source.read(volume, at, buf, offset, length);
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        }

        IOException explain(Exception e) {
            if (failure != null) return failure;
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof PickerException) return (PickerException) t;
                if (t instanceof WrongPasswordException || t instanceof UnsupportedRarEncryptedException) {
                    return new PickerException("This RAR needs a password, which isn't supported.");
                }
            }
            return e instanceof IOException ? (IOException) e
                    : new PickerException("The RAR is damaged, or of a type that isn't supported.");
        }
    }

    /** Unpacking keeps this much of the last output in memory, as chosen by who made the RAR. */
    private static long memory() {
        return Runtime.getRuntime().maxMemory() / 2;
    }

    private static Archive open(Source s, int first) throws RarException, IOException {
        VolumeManager volumes = (archive, last) -> {
            int next = last == null ? first : ((Part) last).number + 1;
            return next < s.volumes() ? new Part(archive, s, next) : null;
        };
        return new Archive(volumes, ArchiveOptions.builder().maxDictionarySize(memory()).build());
    }

    static List<Item> list(Source source) throws IOException {
        Reader s = new Reader(source);
        List<Item> items = new ArrayList<>();
        try (Archive a = open(s, 0)) {
            for (int v = 0; v < s.volumes(); v++) {
                if (v > 0) a.setVolume(new Part(a, s, v));
                for (FileHeader h : a.getFileHeaders()) {
                    if (h.isDirectory()) continue;
                    Item e;
                    if (h.isSplitBefore()) {
                        e = items.isEmpty() ? null : items.get(items.size() - 1);
                        if (e == null || !e.unfinished) continue; // Its start is missing.
                    } else {
                        e = new Item();
                        e.name = h.getFileName().replace('\\', '/');
                        e.size = h.getFullUnpackSize();
                        e.volume = v;
                        e.header = h.getPositionInFile();
                        e.solid = h.isSolid() && !items.isEmpty();
                        boolean stored = h.getUnpMethod() == 0 || h.getUnpMethod() == 0x30;
                        if (h.isEncrypted()) {
                            e.problem = "It needs a password, which isn't supported.";
                        } else if (h.getRedirection() != null || h.isUnpSizeUnknown()) {
                            e.problem = "This type of file isn't supported.";
                        } else if (!stored && h.getRar5WinSize() > memory()) {
                            e.problem = "Unpacking it needs more memory than this device allows.";
                        }
                        items.add(e);
                    }
                    long start = h.getDataStartOffset(false);
                    e.ranges.add(new long[]{v, start, start + h.getFullPackSize()});
                    e.packed += h.getFullPackSize();
                    e.unfinished = h.isSplitAfter();
                    // Only the last part has the checksum of the whole file.
                    e.checksum = h.hasFileCrc();
                    e.crc = h.getFileCRC() & 0xffffffffL;
                }
            }
        } catch (RarException | IOException | RuntimeException e) {
            throw s.explain(e);
        }
        if (items.isEmpty()) throw new PickerException("No files found in this RAR. It may need a "
                + "password, which isn't supported.");
        // A file that can't be unpacked also breaks those that depend on it.
        for (int i = 1; i < items.size(); i++) {
            Item e = items.get(i), before = items.get(i - 1);
            if (e.solid && e.problem == null && !before.supported()) e.problem = before.problem();
        }
        return items;
    }

    /**
     * Everything that has to be unpacked to get some files, in groups that don't depend on each
     * other. Only solid RARs have groups of more than one file.
     */
    static List<List<Item>> groups(List<Item> all, Set<? extends ZipIndex.Entry> wanted) {
        List<List<Item>> groups = new ArrayList<>();
        List<Item> group = new ArrayList<>();
        int used = 0;
        for (int i = 0; i <= all.size(); i++) {
            if (i == all.size() || !all.get(i).solid) {
                if (used > 0) groups.add(new ArrayList<>(group.subList(0, used)));
                group.clear();
                used = 0;
                if (i == all.size()) break;
            }
            group.add(all.get(i));
            if (wanted.contains(all.get(i))) used = group.size();
        }
        return groups;
    }

    /** Unpacks files as soon as they are ready, until all are done or it's stopped. */
    static void unpack(Source source, List<List<Item>> groups, Set<? extends ZipIndex.Entry> wanted,
                       Predicate<Item> ready, BooleanSupplier stop, Save save)
            throws InterruptedException {
        List<List<Item>> left = new ArrayList<>(groups);
        Reader s = new Reader(source);
        Archive a = null;
        try {
            while (!left.isEmpty() && !stop.getAsBoolean()) {
                List<Item> group = null;
                for (List<Item> g : left) {
                    if (ready.test(g.get(0))) {
                        group = g;
                        break;
                    }
                }
                if (group == null) {
                    Thread.sleep(200);
                    continue;
                }
                left.remove(group);
                String failure = null;
                for (Item e : group) {
                    if (stop.getAsBoolean()) return;
                    if (failure == null) {
                        try {
                            if (a == null || group.get(0) == e && volume(a) != e.volume) {
                                close(a);
                                a = open(s, e.volume);
                            } else if (volume(a) != e.volume) {
                                a.setVolume(new Part(a, s, e.volume));
                            }
                            Archive archive = a;
                            Data data = out -> extract(archive, s, e, out);
                            if (wanted.contains(e)) save.file(e, data);
                            else data.writeTo(null);
                            continue;
                        } catch (RarException | IOException | RuntimeException ex) {
                            failure = s.explain(ex).getMessage();
                        } catch (OutOfMemoryError ex) {
                            failure = "Unpacking it needs more memory than this device allows.";
                        }
                        close(a);
                        a = null;
                        s.failure = null;
                        if (stop.getAsBoolean()) return;
                    }
                    if (wanted.contains(e)) save.failed(e, failure);
                }
            }
        } finally {
            close(a);
        }
    }

    private static int volume(Archive a) {
        return ((Part) a.getVolume()).number;
    }

    private static void close(Archive a) {
        try {
            if (a != null) a.close();
        } catch (IOException ignored) {
            // Was only read from.
        }
    }

    /** @param out where to write the file, or null to only get past it */
    private static void extract(Archive a, Reader s, Item e, OutputStream out) throws IOException {
        FileHeader header = null;
        for (FileHeader h : a.getFileHeaders()) if (h.getPositionInFile() == e.header) header = h;
        if (header == null) throw new PickerException("The RAR is damaged at this file.");
        CRC32 crc = new CRC32();
        long[] size = {0};
        try {
            a.extractFile(header, new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int offset, int length) throws IOException {
                    size[0] += length;
                    if (size[0] > e.size) throw new PickerException("The RAR is damaged at this file.");
                    crc.update(b, offset, length);
                    if (out != null) out.write(b, offset, length);
                }
            });
        } catch (CrcErrorException ex) {
            // For split files in old RARs the library compares with the wrong checksum.
            if (!e.checksum) size[0] = -1;
        } catch (RarException | RuntimeException ex) {
            throw s.explain(ex);
        }
        if (size[0] != e.size || e.checksum && crc.getValue() != e.crc) {
            throw new PickerException("The RAR is damaged at this file (checksum mismatch).");
        }
    }
}
