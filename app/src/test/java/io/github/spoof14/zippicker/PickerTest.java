package io.github.spoof14.zippicker;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.List;

public class PickerTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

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
            p.open(s.url("/moved"));
            assertEquals("blåbær.txt", p.entries().get(4).name);
            p.start(List.of(0, 1, 2, 3));
            Picker.Job j = finish(p);
            assertEquals(List.of(), j.errors);
            assertEquals(4, j.done);
            assertEquals(j.total, j.bytes);

            p.start(List.of(0, 4));
            j = finish(p);
            assertEquals(1, j.skipped);
            assertEquals(2, j.done);
        }
        assertArrayEquals(TestServer.RAW, bytes(p.root, "photos/raw.bin"));
        assertArrayEquals(TestServer.TEXT, bytes(p.root, "photos/notes.txt"));
        assertEquals(0, bytes(p.root, "empty.txt").length);
        assertEquals("stays inside the folder", 1, bytes(p.root, "evil.txt").length);
        assertEquals("no leftovers", 2, new File(p.root, "photos").list().length);
    }

    @Test
    public void stopKeepsNoPartialFile() throws Exception {
        Picker p = new Picker(tmp.getRoot());
        try (TestServer s = new TestServer(TestServer.sampleZip())) {
            p.open(s.url("/x.zip"));
            p.start(List.of(0));
            while (p.job().bytes == 0) Thread.sleep(5);
            p.stop();
            assertEquals(0, finish(p).done);
        }
        assertEquals(0, new File(tmp.getRoot(), "photos").list().length);
    }

    @Test
    public void reportsDamagedData() throws Exception {
        byte[] zip = TestServer.sampleZip();
        zip[1000] ^= 1;
        Picker p = new Picker(tmp.getRoot());
        try (TestServer s = new TestServer(zip)) {
            p.open(s.url("/x.zip"));
            p.start(List.of(0));
            assertEquals(1, finish(p).errors.size());
        }
        assertFalse(new File(tmp.getRoot(), "photos/raw.bin").exists());
    }

    @Test
    public void explainsUnusableLinks() throws Exception {
        try (TestServer s = new TestServer(new byte[100])) {
            String[][] cases = {{s.url("/gone"), "expired"}, {s.url("/page"), "web page"},
                    {s.url("/norange"), "partial downloads"}, {s.url("/x"), "isn't a ZIP"},
                    {"ftp://x/y", "must start with"}};
            for (String[] c : cases) {
                Exception e = assertThrows(PickerException.class,
                        () -> new Picker(tmp.getRoot()).open(c[0]));
                assertTrue(e.getMessage(), e.getMessage().contains(c[1]));
            }
        }
    }

    /** One stored file, "a", with every ZIP64 field in use and junk in front. */
    @Test
    public void readsZip64() throws Exception {
        byte[] data = {'h', 'i'};
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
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
            p.open(s.url("/x.zip"));
            p.start(List.of(0));
            assertEquals(List.of(), finish(p).errors);
        }
        assertArrayEquals(data, bytes(tmp.getRoot(), "a"));
    }
}
