package io.github.spoof14.zippicker;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** The opened ZIP and the current download. Has no Android code, so it runs in plain unit tests. */
class Picker {
    /** Progress of one download. Written by its worker thread, read by the screen. */
    static class Job {
        final long began = System.nanoTime();
        final List<String> errors = new CopyOnWriteArrayList<>();
        int files, skipped;
        long total;
        volatile boolean running = true, stop;
        volatile String current = "";
        volatile int done;
        volatile long bytes;

        double seconds() {
            return (System.nanoTime() - began) / 1e9;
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

    synchronized void start(List<Integer> ids) throws IOException {
        requireIdle();
        List<ZipIndex.Entry> todo = new ArrayList<>();
        long need = 0;
        Job j = new Job();
        for (int id : ids) {
            ZipIndex.Entry e = entries.get(id);
            j.files++;
            if (have(e)) {
                j.skipped++;
            } else {
                todo.add(e);
                need += e.size;
                j.total += e.packed;
            }
        }
        if (j.files == 0) throw new PickerException("Choose at least one file.");
        j.done = j.skipped;
        if (!root.isDirectory() && !root.mkdirs()) {
            throw new PickerException("Can't create the folder " + root + ". Check that Zip Picker "
                    + "is allowed to use storage.");
        }
        long free = root.getUsableSpace();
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

    private boolean have(ZipIndex.Entry e) {
        try {
            File f = safePath(root, e.name);
            return f.isFile() && f.length() == e.size;
        } catch (PickerException ex) {
            return false;
        }
    }

    private void run(Job j, Remote r, List<ZipIndex.Entry> todo) {
        try {
            for (ZipIndex.Entry e : todo) {
                if (j.stop) break;
                j.current = e.name;
                long before = j.bytes;
                try {
                    if (fetch(j, r, e)) j.done++;
                } catch (IOException | RuntimeException ex) {
                    String name = e.name.substring(e.name.lastIndexOf('/') + 1);
                    j.errors.add(name + ": " + ex.getMessage());
                    j.bytes = before + e.packed;
                }
            }
        } finally {
            j.running = false;
        }
    }

    /** Saves one file. Returns false if the user stopped it. */
    private boolean fetch(Job j, Remote r, ZipIndex.Entry e) throws IOException {
        if (!e.supported()) {
            throw new PickerException("Its password or compression type isn't supported.");
        }
        byte[] head = r.read(e.offset, 30);
        if (head[0] != 'P' || head[1] != 'K' || head[2] != 3 || head[3] != 4) {
            throw new PickerException("The ZIP is damaged at this file.");
        }
        long data = e.offset + 30 + ZipIndex.u16(ZipIndex.wrap(head), 26)
                + ZipIndex.u16(ZipIndex.wrap(head), 28);
        File dest = safePath(root, e.name);
        File dir = dest.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new PickerException("Can't create its folder.");
        }
        File part = new File(dir, dest.getName() + ".part");
        Inflater inflater = e.method == 8 ? new Inflater(true) : null;
        try {
            CRC32 crc = new CRC32();
            long[] size = {0};
            byte[] buf = new byte[64 * 1024];
            try (OutputStream file = new FileOutputStream(part)) {
                Remote.Sink save = (bytes, n) -> {
                    size[0] += n;
                    if (size[0] > e.size) throw new PickerException("The ZIP is damaged at this file.");
                    crc.update(bytes, 0, n);
                    file.write(bytes, 0, n);
                };
                r.stream(data, e.packed, () -> j.stop, (bytes, n) -> {
                    if (inflater == null) {
                        save.accept(bytes, n);
                    } else {
                        inflate(inflater, bytes, n, buf, save);
                    }
                    j.bytes += n;
                });
            }
            if (j.stop) return false;
            if (size[0] != e.size || crc.getValue() != e.crc) {
                throw new PickerException("It arrived damaged (checksum mismatch). Try it again.");
            }
            if (!part.renameTo(dest)) {
                throw new PickerException("Can't save it. A file with this name may already exist.");
            }
            return true;
        } finally {
            if (inflater != null) inflater.end();
            part.delete();
        }
    }

    private static void inflate(Inflater inf, byte[] in, int n, byte[] buf, Remote.Sink out)
            throws IOException {
        inf.setInput(in, 0, n);
        try {
            int got;
            while ((got = inf.inflate(buf)) > 0) out.accept(buf, got);
        } catch (DataFormatException ex) {
            throw new PickerException("The ZIP is damaged at this file.");
        }
    }

    /** Maps a name from the ZIP to a path that always stays inside {@code root}. */
    static File safePath(File root, String name) throws PickerException {
        File f = root;
        for (String p : name.split("/")) {
            p = p.replaceAll("[\\x00-\\x1f:*?\"<>|]", "_").replaceAll("[. ]+$", "");
            if (!p.isEmpty()) f = new File(f, p);
        }
        if (f == root) throw new PickerException("This file has no usable name.");
        return f;
    }
}
