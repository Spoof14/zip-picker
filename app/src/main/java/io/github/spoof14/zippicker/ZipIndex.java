package io.github.spoof14.zippicker;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Reads the list of files at the end of a ZIP, including ZIP64 (over 4 GB). */
class ZipIndex {
    static class Entry {
        String name;
        int method, nameLength;
        boolean encrypted;
        /** Whether crc is known. */
        boolean checksum = true;
        long crc, packed, size, offset;

        boolean supported() {
            return !encrypted && (method == 0 || method == 8);
        }
    }

    private static final int END = 0x06054b50, END64 = 0x06064b50, LOCATOR64 = 0x07064b50;
    private static final int CENTRAL = 0x02014b50;
    private static final int MAX_INDEX = 128 << 20;

    static List<Entry> read(Remote remote) throws IOException {
        try {
            return parse(remote);
        } catch (IndexOutOfBoundsException | IllegalArgumentException | BufferUnderflowException e) {
            throw new PickerException("The ZIP is damaged.");
        }
    }

    private static List<Entry> parse(Remote remote) throws IOException {
        // End record (22) + longest comment (65535) + ZIP64 locator (20) and record (56).
        int tailSize = (int) Math.min(remote.size(), 65_633);
        long tailStart = remote.size() - tailSize;
        ByteBuffer tail = wrap(remote.read(tailStart, tailSize));
        int end = tailSize - 22;
        while (end >= 0 && !(tail.getInt(end) == END
                && end + 22 + u16(tail, end + 20) <= tailSize)) {
            end--;
        }
        if (end < 0) {
            throw new PickerException("This isn't a ZIP file, or it's damaged. RARs only work in a torrent, and 7z doesn't work.");
        }
        long indexSize = u32(tail, end + 12), indexStart = u32(tail, end + 16);
        long recordPos = tailStart + end;
        if (end >= 20 && tail.getInt(end - 20) == LOCATOR64) {
            recordPos = tail.getLong(end - 12);
            ByteBuffer rec = wrap(remote.read(recordPos, 56));
            if (rec.getInt(0) != END64) throw new PickerException("The ZIP is damaged.");
            indexSize = rec.getLong(40);
            indexStart = rec.getLong(48);
        }
        // Self-extracting ZIPs have a program in front, which shifts every offset.
        long shift = recordPos - indexSize - indexStart;
        if (indexSize < 0 || indexStart < 0 || shift < 0) {
            throw new PickerException("The ZIP is damaged.");
        }
        if (indexSize > MAX_INDEX) throw new PickerException("This ZIP has too many files.");
        ByteBuffer b = wrap(remote.read(indexStart + shift, (int) indexSize));

        List<Entry> entries = new ArrayList<>();
        int p = 0;
        while (p + 46 <= indexSize && b.getInt(p) == CENTRAL) {
            Entry e = new Entry();
            int flags = u16(b, p + 8);
            e.encrypted = (flags & 1) != 0;
            e.method = u16(b, p + 10);
            e.crc = u32(b, p + 16);
            e.packed = u32(b, p + 20);
            e.size = u32(b, p + 24);
            e.offset = u32(b, p + 42);
            int nameLen = u16(b, p + 28), extraLen = u16(b, p + 30), commentLen = u16(b, p + 32);
            e.nameLength = nameLen;
            byte[] name = new byte[nameLen];
            b.position(p + 46);
            b.get(name);
            e.name = decode(name).replace('\\', '/');
            readZip64(e, b, p + 46 + nameLen, extraLen);
            e.offset += shift;
            if (e.packed < 0 || e.size < 0 || e.offset < 0) {
                throw new PickerException("The ZIP is damaged.");
            }
            if (!e.name.endsWith("/")) entries.add(e);
            p += 46 + nameLen + extraLen + commentLen;
        }
        if (p != indexSize && entries.isEmpty()) throw new PickerException("The ZIP is damaged.");
        return entries;
    }

    /** Sizes and offsets that don't fit in 32 bits are stored in an extra field. */
    private static void readZip64(Entry e, ByteBuffer b, int at, int length) {
        int end = at + length;
        while (at + 4 <= end) {
            int id = u16(b, at), size = u16(b, at + 2);
            at += 4;
            if (id == 1) {
                int q = at;
                if (e.size == 0xFFFFFFFFL) { e.size = b.getLong(q); q += 8; }
                if (e.packed == 0xFFFFFFFFL) { e.packed = b.getLong(q); q += 8; }
                if (e.offset == 0xFFFFFFFFL) { e.offset = b.getLong(q); }
                return;
            }
            at += size;
        }
    }

    /** Many tools write UTF-8 without saying so; the ZIP standard's fallback is code page 437. */
    private static String decode(byte[] name) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(name)).toString();
        } catch (CharacterCodingException e) {
            return new String(name, Charset.isSupported("IBM437")
                    ? Charset.forName("IBM437") : StandardCharsets.ISO_8859_1);
        }
    }

    static ByteBuffer wrap(byte[] data) {
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    }

    static int u16(ByteBuffer b, int at) {
        return b.getShort(at) & 0xFFFF;
    }

    private static long u32(ByteBuffer b, int at) {
        return b.getInt(at) & 0xFFFFFFFFL;
    }
}
