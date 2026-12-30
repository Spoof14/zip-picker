package io.github.spoof14.zippicker;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class PickerTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static Picker.Options connections(int n) {
        Picker.Options o = new Picker.Options();
        o.connections = n;
        return o;
    }

    private static Picker.Job finish(Picker p) throws InterruptedException {
        for (int i = 0; i < 600 && p.job().running; i++) Thread.sleep(50);
        assertFalse("still running", p.job().running);
        return p.job();
    }

    private static byte[] bytes(File root, String name) throws IOException {
        return Files.readAllBytes(new File(root, name).toPath());
    }

    @Test
    public void downloadsChosenFilesOverABadConnection() throws Exception {
        Picker p = new Picker(new File(tmp.getRoot(), "out"));
        try (TestServer s = new TestServer(TestServer.sampleZip())) {
            p.open(s.url("/moved"), null);
            assertEquals("blåbær.txt", p.entries().get(4).name);
            p.start(List.of(0, 1, 2, 3), connections(4), false);
            Picker.Job j = finish(p);
            assertEquals(List.of(), j.errors);
            assertEquals(4, j.done.get());
            assertEquals(j.total, j.bytes.get());

            p.start(List.of(0, 4), connections(4), false);
            j = finish(p);
            assertEquals(1, j.skipped);
            assertEquals(2, j.done.get());
        }
        assertArrayEquals(TestServer.RAW, bytes(p.root, "photos/raw.bin"));
        assertArrayEquals(TestServer.TEXT, bytes(p.root, "photos/notes.txt"));
        assertEquals(0, bytes(p.root, "empty.txt").length);
        assertEquals("stays inside the folder", 1, bytes(p.root, "evil.txt").length);
        assertEquals("no leftovers", 2, new File(p.root, "photos").list().length);
    }

    /** The same data twice: once stored as it is, once deflated. */
    private static byte[] bigZip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            CRC32 crc = new CRC32();
            crc.update(data);
            ZipEntry stored = new ZipEntry("stored.bin");
            stored.setMethod(ZipEntry.STORED);
            stored.setSize(data.length);
            stored.setCrc(crc.getValue());
            z.putNextEntry(stored);
            z.write(data);
            z.closeEntry();
            TestServer.add(z, "deflated.bin", data);
        }
        return out.toByteArray();
    }

    @Test
    public void continuesStoppedFiles() throws Exception {
        byte[] data = new byte[32_000_000];
        new Random(2).nextBytes(data);
        byte[] zip = bigZip(data);
        Picker p = new Picker(tmp.getRoot());
        try (TestServer s = new TestServer(zip)) {
            s.cut = 3_000_000;
            s.delay = 5;
            p.open(s.url("/x.zip"), null);
            for (int id = 0; id < 2; id++) {
                s.sent.set(0);
                p.start(List.of(id), connections(2), false);
                while (p.job().bytes.get() < 24_000_000) Thread.sleep(5);
                p.stop();
                assertEquals(0, finish(p).done.get());
                long before = s.sent.get();
                p.start(List.of(id), connections(2), false);
                Picker.Job j = finish(p);
                assertEquals(List.of(), j.errors);
                assertEquals(1, j.done.get());
                assertEquals(j.total, j.bytes.get());
                long again = s.sent.get() - before;
                // At most 4 pieces of 4 MB are lost by stopping, so at least 7 MB was kept.
                assertTrue("sent again: " + again, again < 25_000_000);
            }
            assertTrue("connections: " + s.mostOpen, s.mostOpen.get() >= 2);
        }
        assertArrayEquals(data, bytes(p.root, "stored.bin"));
        assertArrayEquals(data, bytes(p.root, "deflated.bin"));
        assertEquals("no leftovers", 2, p.root.list().length);
    }

    @Test
    public void downloadsManyFilesAtOnce() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> ids = new ArrayList<>();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (int i = 0; i < 300; i++) {
                TestServer.add(z, "d" + i % 7 + "/" + i, ("file " + i).getBytes());
                ids.add(i);
            }
        }
        for (int lanes : new int[]{1, 8, 32}) {
            Picker p = new Picker(new File(tmp.getRoot(), "lanes" + lanes));
            try (TestServer s = new TestServer(out.toByteArray())) {
                p.open(s.url("/x.zip"), null);
                p.start(ids, connections(lanes), false);
                assertEquals(List.of(), finish(p).errors);
                assertEquals(300, p.job().done.get());
                assertTrue("connections: " + s.mostOpen, s.mostOpen.get() <= lanes + 1);
            }
            for (int i : ids) {
                assertEquals("file " + i, new String(bytes(p.root, "d" + i % 7 + "/" + i)));
            }
        }
    }

    @Test
    public void expiredLinkStopsWithOneError() throws Exception {
        Picker p = new Picker(tmp.getRoot());
        try (TestServer s = new TestServer(TestServer.sampleZip())) {
            p.open(s.url("/x.zip"), null);
            s.gone = true;
            p.start(List.of(0, 1, 2, 4), connections(4), false);
            Picker.Job j = finish(p);
            assertEquals(1, j.errors.size());
            assertTrue(j.errors.get(0), j.errors.get(0).contains("expired"));
        }
    }

    @Test
    public void savesToOneChosenFolder() throws Exception {
        Picker p = new Picker(new File(tmp.getRoot(), "unused"));
        try (TestServer s = new TestServer(TestServer.sampleZip())) {
            p.open(s.url("/x.zip"), null);
            Picker.Options o = new Picker.Options();
            o.folder = new File(tmp.getRoot(), "chosen");
            o.flat = true;
            p.start(List.of(0, 1), o, false);
            assertEquals(List.of(), finish(p).errors);
            assertArrayEquals(TestServer.RAW, bytes(o.folder, "raw.bin"));
            assertEquals(2, o.folder.list().length);
            assertFalse(p.root.exists());
        }
    }

    @Test
    public void changesConnectionsDuringADownload() throws Exception {
        byte[] data = new byte[32_000_000];
        Picker p = new Picker(tmp.getRoot());
        try (TestServer s = new TestServer(bigZip(data))) {
            s.cut = Integer.MAX_VALUE;
            s.delay = 20;
            p.open(s.url("/x.zip"), null);
            p.start(List.of(0), connections(1), false);
            Thread.sleep(500);
            assertEquals(1, s.open.get());
            p.job().setConnections(4);
            waitForConnections(s, 4);
            p.job().setConnections(1);
            waitForConnections(s, 1);
            Thread.sleep(300);
            assertEquals(1, s.open.get());
            assertTrue(p.job().running);
            p.job().setConnections(8);
            assertEquals(List.of(), finish(p).errors);
        }
        assertArrayEquals(data, bytes(p.root, "stored.bin"));
    }

    private static void waitForConnections(TestServer s, int n) throws InterruptedException {
        for (int i = 0; i < 300 && s.open.get() != n; i++) Thread.sleep(10);
        assertEquals(n, s.open.get());
    }

    @Test
    public void keepsToTheSpeedLimit() throws Exception {
        Picker p = new Picker(tmp.getRoot());
        try (TestServer s = new TestServer(TestServer.sampleZip())) {
            p.open(s.url("/x.zip"), null);
            Picker.Options o = connections(4);
            o.speedLimit = 350_000;
            p.start(List.of(0), o, false); // 700 KB
            assertEquals(List.of(), finish(p).errors);
        }
        assertTrue("took " + p.job().seconds(), p.job().seconds() > 1.8);
    }

    @Test
    public void waitsWhilePaused() throws Exception {
        Picker p = new Picker(tmp.getRoot());
        try (TestServer s = new TestServer(TestServer.sampleZip())) {
            s.delay = 30;
            p.open(s.url("/x.zip"), null);
            p.start(List.of(0), connections(1), true);
            Thread.sleep(600);
            assertEquals("starts paused", 0, p.job().received.get());
            p.job().paused = false;
            while (p.job().received.get() == 0) Thread.sleep(5);
            p.job().paused = true;
            Thread.sleep(300);
            long before = p.job().received.get();
            Thread.sleep(600);
            assertEquals("stays paused", before, p.job().received.get());
            assertTrue(p.job().running);
            p.job().paused = false;
            assertEquals(List.of(), finish(p).errors);
        }
        assertArrayEquals(TestServer.RAW, bytes(p.root, "photos/raw.bin"));
    }

    @Test
    public void reportsDamagedData() throws Exception {
        byte[] zip = TestServer.sampleZip();
        zip[1000] ^= 1;
        Picker p = new Picker(tmp.getRoot());
        try (TestServer s = new TestServer(zip)) {
            p.open(s.url("/x.zip"), null);
            p.start(List.of(0), connections(4), false);
            assertEquals(1, finish(p).errors.size());
        }
        assertFalse(new File(tmp.getRoot(), "photos/raw.bin").exists());
    }

    @Test
    public void checksSavedFilesAndReplacesDamagedOnes() throws Exception {
        Picker p = new Picker(tmp.getRoot());
        File raw = new File(p.root, "photos/raw.bin"), text = new File(p.root, "photos/notes.txt");
        byte[] damaged = TestServer.RAW.clone();
        damaged[9] ^= 1;
        try (TestServer s = new TestServer(TestServer.sampleZip())) {
            p.open(s.url("/x.zip"), null);
            assertThrows(PickerException.class, () -> p.check(List.of(), connections(4)));
            p.start(List.of(0, 1, 3), connections(4), false);
            finish(p);
            long before = s.sent.get();
            p.check(List.of(), connections(4));
            assertEquals("only files that are there", 3, finish(p).files);
            assertEquals(3, p.job().done.get());
            assertEquals(p.job().total, p.job().bytes.get());

            Files.write(raw.toPath(), damaged);
            Files.write(text.toPath(), new byte[5]);
            p.check(List.of(0, 1, 3, 4), connections(4));
            Picker.Job j = finish(p);
            assertEquals(1, j.done.get());
            assertEquals(Set.of(0, 1), new HashSet<>(j.damaged));
            assertEquals(List.of(4), j.missing);
            assertEquals(2, j.errors.size());
            assertArrayEquals("only reads", damaged, bytes(p.root, "photos/raw.bin"));
            assertEquals("needs no network", before, s.sent.get());

            // The right size isn't enough to skip a damaged file, not even after a restart.
            s.gone = true;
            p.start(List.of(0), connections(4), false);
            assertEquals(1, finish(p).errors.size());
            assertArrayEquals("kept until replaced", damaged, bytes(p.root, "photos/raw.bin"));
            s.gone = false;
            Picker restarted = new Picker(p.root);
            restarted.open(s.url("/x.zip"), null);
            restarted.start(List.of(0, 1, 3, 4), connections(4), false);
            assertEquals(List.of(), finish(restarted).errors);
            assertEquals(1, restarted.job().skipped);
            restarted.check(List.of(0, 1, 3, 4), connections(4));
            assertEquals(4, finish(restarted).done.get());
        }
        assertArrayEquals(TestServer.RAW, bytes(p.root, "photos/raw.bin"));
        assertEquals("no leftovers", 2, new File(p.root, "photos").list().length);
    }

    @Test
    public void explainsUnusableLinks() throws Exception {
        try (TestServer s = new TestServer(new byte[100])) {
            String[][] cases = {{s.url("/gone"), "expired"}, {s.url("/page"), "web page"},
                    {s.url("/norange"), "partial downloads"}, {s.url("/x"), "isn't a ZIP"},
                    {"ftp://x/y", "must start with"}};
            for (String[] c : cases) {
                Exception e = assertThrows(PickerException.class,
                        () -> new Picker(tmp.getRoot()).open(c[0], null));
                assertTrue(e.getMessage(), e.getMessage().contains(c[1]));
            }
        }
    }

    /** One stored file, "a", with every ZIP64 field in use and junk in front. */
    @Test
    public void readsZip64() throws Exception {
        byte[] data = {'h', 'i'};
        CRC32 crc = new CRC32();
        crc.update(data);
        ByteBuffer b = ByteBuffer.allocate(1000).order(ByteOrder.LITTLE_ENDIAN);
        int junk = 7;
        b.put(new byte[junk]);
        b.putInt(0x04034b50).put(new byte[22]).putShort((short) 1).putShort((short) 0)
                .put((byte) 'a').put(data);
        int index = b.position();
        b.putInt(0x02014b50).put(new byte[12]).putInt((int) crc.getValue()).putInt(-1).putInt(-1)
                .putShort((short) 1).putShort((short) 28).put(new byte[10]).putInt(-1).put((byte) 'a')
                .putShort((short) 1).putShort((short) 24).putLong(2).putLong(2).putLong(0);
        int record = b.position();
        b.putInt(0x06064b50).putLong(44).put(new byte[12]).putLong(1).putLong(1)
                .putLong(record - index).putLong(index - junk);
        b.putInt(0x07064b50).putInt(0).putLong(record).putInt(1);
        b.putInt(0x06054b50).putInt(0).putInt(-1).putInt(-1).putInt(-1).putShort((short) 0);
        byte[] zip = new byte[b.position()];
        b.flip();
        b.get(zip);

        Picker p = new Picker(tmp.getRoot());
        try (TestServer s = new TestServer(zip)) {
            p.open(s.url("/x.zip"), null);
            p.start(List.of(0), connections(4), false);
            assertEquals(List.of(), finish(p).errors);
        }
        assertArrayEquals(data, bytes(tmp.getRoot(), "a"));
    }
}
