package io.github.spoof14.zippicker;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Lists and unpacks RARs made by the official program. */
public class RarTest {
    /** RARs in memory. Counts what is read. */
    private static class Memory implements Rar.Source {
        final List<byte[]> volumes = new ArrayList<>();
        long read;

        Memory(String... names) throws Exception {
            for (String name : names) volumes.add(TestSeeder.read(name));
        }

        @Override
        public int volumes() {
            return volumes.size();
        }

        @Override
        public long size(int volume) {
            return volumes.get(volume).length;
        }

        @Override
        public void read(int volume, long at, byte[] buf, int offset, int length) {
            System.arraycopy(volumes.get(volume), (int) at, buf, offset, length);
            read += length;
        }
    }

    private static final String[] SPLIT =
            {"split.part1.rar", "split.part2.rar", "split.part3.rar", "split.part4.rar"};
    private static List<Rar.Item> list(Memory rar) throws java.io.IOException {
        List<ZipIndex.Entry> volumes = new ArrayList<>();
        for (byte[] data : rar.volumes) {
            ZipIndex.Entry e = new ZipIndex.Entry();
            e.name = "x.rar";
            e.size = data.length;
            volumes.add(e);
        }
        Rar.Opened in = new Rar.Opened(volumes, new java.io.File("unused"));
        Rar.list(rar, in, () -> { });
        assertTrue(in.complete());
        return in.items();
    }

    private final Map<String, byte[]> saved = new HashMap<>();
    private final Map<String, String> failed = new HashMap<>();

    private void unpack(Memory rar, String... names) throws Exception {
        List<Rar.Item> all = list(rar);
        Set<ZipIndex.Entry> wanted = new HashSet<>();
        for (Rar.Item e : all) if (List.of(names).contains(e.name)) wanted.add(e);
        assertEquals(names.length, wanted.size());
        rar.read = 0;
        Rar.unpack(rar, Rar.groups(all, wanted), wanted, e -> true, () -> false, new Rar.Save() {
            @Override
            public void file(Rar.Item e, Rar.Data data) throws java.io.IOException {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                data.writeTo(out);
                saved.put(e.name, out.toByteArray());
            }

            @Override
            public void failed(Rar.Item e, String why) {
                failed.put(e.name, why);
            }
        });
    }

    private void assertSaved(String... names) {
        assertEquals(Map.of(), failed);
        assertEquals(Set.of(names), saved.keySet());
        for (String name : names) assertArrayEquals(name, TestSeeder.inRar(name), saved.get(name));
    }

    @Test
    public void listsFilesWithoutReadingThem() throws Exception {
        for (Memory rar : List.of(new Memory("one.rar"), new Memory(SPLIT))) {
            List<Rar.Item> all = list(rar);
            assertEquals(List.of(TestSeeder.IN_RAR), all.stream().map(e -> e.name).toList());
            for (Rar.Item e : all) {
                assertTrue(e.name, e.supported());
                assertEquals(TestSeeder.inRar(e.name).length, e.size);
            }
            assertTrue("read " + rar.read, rar.read < 2000);
        }
    }

    @Test
    public void unpacksEverything() throws Exception {
        unpack(new Memory("one.rar"), TestSeeder.IN_RAR);
        assertSaved(TestSeeder.IN_RAR);
        saved.clear();
        unpack(new Memory(SPLIT), TestSeeder.IN_RAR);
        assertSaved(TestSeeder.IN_RAR);
    }

    @Test
    public void readsOnlyWhatOneFileNeeds() throws Exception {
        Memory one = new Memory("one.rar");
        unpack(one, "media/2.bin");
        assertSaved("media/2.bin");
        assertTrue("read " + one.read, one.read < 155_000);

        // In a solid RAR that includes the files before it, but not those after it.
        saved.clear();
        Memory solid = new Memory(SPLIT);
        unpack(solid, "media/1.bin");
        assertSaved("media/1.bin");
        assertTrue("read " + solid.read, solid.read > 200_000 && solid.read < 260_000);
    }

    @Test
    public void reportsDamage() throws Exception {
        Memory rar = new Memory("one.rar");
        Rar.Item second = list(rar).get(3);
        rar.volumes.get(0)[(int) second.ranges.get(0)[1] + 1000] ^= 1;
        unpack(rar, "media/1.bin", "media/2.bin", "media/3.bin");
        assertEquals(Set.of("media/2.bin"), failed.keySet());
        failed.clear();
        saved.remove("media/2.bin"); // Whoever saves it has to throw it away.
        assertSaved("media/1.bin", "media/3.bin");
    }

    @Test
    public void saysWhichFilesNeedAMissingPart() throws Exception {
        List<Rar.Item> all = list(new Memory("split.part1.rar", "split.part2.rar"));
        assertTrue(all.get(0).supported());
        Rar.Item cut = all.get(all.size() - 1);
        assertFalse(cut.supported());
        assertTrue(cut.problem(), cut.problem().contains("missing"));
    }

    @Test
    public void refusesOtherFiles() throws Exception {
        Memory other = new Memory("v1.torrent");
        assertThrows(PickerException.class, () -> list(other));
    }

    private static List<String> found(String... names) {
        List<ZipIndex.Entry> entries = new ArrayList<>();
        for (String name : names) {
            ZipIndex.Entry e = new ZipIndex.Entry();
            e.name = name;
            entries.add(e);
        }
        return Rar.find(entries).values().stream()
                .map(v -> String.join(" ", v.stream().map(e -> e.name).toList())).sorted().toList();
    }

    @Test
    public void putsVolumesInOrder() {
        assertEquals(List.of("a.rar", "b/x.part01.rar b/x.part02.rar b/x.part03.rar"),
                found("a.rar", "b/x.part02.rar", "b/x.part03.rar", "notes.txt", "b/x.part01.rar"));
        assertEquals(List.of("Old.rar Old.r00 Old.r01"), found("Old.r01", "Old.r00", "Old.rar"));
        // Without the first one there is nothing to open.
        assertEquals(List.of(), found("x.part2.rar", "x.part3.rar", "y.r00"));
    }
}
