package io.github.spoof14.zippicker;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A file on a web server, read in byte ranges. */
class Remote {
    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");
    /** The name in a header, which can be encoded, in quotes or neither. */
    private static final Pattern NAME = Pattern.compile("(?i)filename(?:\\*=[^']*'[^']*'([^;\\s]+)"
            + "|=\"([^\"]+)\"|=([^;\"\\s]+))");
    private static final int MAX_RETRIES = 8;

    final String url;
    /** The file's name, as far as the server or the link tells. */
    String name = "";
    /** Enough of the file to tell what it is. */
    private static final int START = 256;
    final byte[] start;
    private volatile long size = -1;

    Remote(String url) throws IOException {
        if (!url.matches("(?i)https?://.+")) {
            throw new PickerException("The link must start with http:// or https://");
        }
        this.url = url;
        HttpURLConnection c = open(0, START - 1);
        try (InputStream in = c.getInputStream()) {
            start = new byte[(int) Math.min(START, size)];
            for (int at = 0, n; at < start.length; at += n) {
                n = in.read(start, at, start.length - at);
                if (n < 0) throw new IOException("the connection was cut off");
            }
            name = name(c);
        } finally {
            c.disconnect();
        }
    }

    private static String name(HttpURLConnection c) {
        String header = c.getHeaderField("Content-Disposition"), name = c.getURL().getPath();
        Matcher m = NAME.matcher(header == null ? "" : header);
        boolean plain = m.find() && m.group(1) == null;
        if (m.reset().find()) name = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
        if (!plain) {
            try {
                name = URLDecoder.decode(name.replace("+", "%2B"), "UTF-8");
            } catch (IOException | IllegalArgumentException ignored) {
                // Then it's fine as it is.
            }
        }
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1).trim();
        return name.isEmpty() ? "file" : name;
    }

    long size() {
        return size;
    }

    private HttpURLConnection open(long start, long end) throws IOException {
        URL target = new URL(url);
        // Redirects are followed by hand: Java won't go from http to https by itself.
        for (int hop = 0; hop < 10; hop++) {
            HttpURLConnection c = (HttpURLConnection) target.openConnection();
            boolean ok = false;
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(30_000);
                c.setReadTimeout(30_000);
                c.setRequestProperty("Range", "bytes=" + start + "-" + end);
                c.setRequestProperty("Accept-Encoding", "identity");
                c.setRequestProperty("User-Agent", "ZipPicker/1.0");
                int code = c.getResponseCode();
                String location = c.getHeaderField("Location");
                if (code >= 300 && code < 400 && location != null) {
                    target = new URL(target, location);
                    if (!target.getProtocol().matches("https?")) {
                        throw new PickerException("The link leads to an unsupported address.");
                    }
                    continue;
                }
                check(c, code, start);
                ok = true;
                return c;
            } finally {
                if (!ok) c.disconnect();
            }
        }
        throw new PickerException("The link redirects too many times.");
    }

    private void check(HttpURLConnection c, int code, long start) throws IOException {
        if (code == 401 || code == 403 || code == 404 || code == 410) {
            throw new LinkException("The server refused the link (HTTP " + code + "). It may have "
                    + "expired: get a fresh download link and open it again.");
        }
        if (code == 416) {
            throw new LinkException("The file is empty or has changed on the server.");
        }
        if (code >= 400) {
            throw new IOException("server error HTTP " + code);
        }
        String range = c.getHeaderField("Content-Range");
        Matcher m = RANGE.matcher(range == null ? "" : range);
        if (code != 206 || !m.find()) {
            String type = c.getContentType();
            throw new PickerException(type != null && type.contains("text/html")
                    ? "That link opens a web page, not a file. Paste the direct download link instead."
                    : "This server doesn't support partial downloads, so single files can't be "
                    + "picked from it.");
        }
        long total = Long.parseLong(m.group(3));
        if (Long.parseLong(m.group(1)) != start || (size >= 0 && total != size)) {
            throw new LinkException("The file changed on the server. Open the link again.");
        }
        size = total;
    }

    /**
     * Reads a whole range, reconnecting where a connection drops. Safe to call from several threads.
     * Calls {@code received} with the size of each piece. Returns null if {@code stopped} says so,
     * and stays disconnected while {@code paused} does.
     */
    byte[] fetch(long start, int length, BooleanSupplier stopped, BooleanSupplier paused,
                 IntConsumer received)
            throws IOException {
        if (start < 0 || length < 0 || start + length > size) {
            throw new PickerException("The ZIP is damaged.");
        }
        byte[] out = new byte[length];
        int pos = 0, fails = 0;
        while (pos < length) {
            if (stopped.getAsBoolean()) return null;
            if (paused.getAsBoolean()) {
                pause(250, stopped);
                continue;
            }
            HttpURLConnection c = null;
            try {
                c = open(start + pos, start + length - 1);
                InputStream in = c.getInputStream();
                while (pos < length && !paused.getAsBoolean()) {
                    if (stopped.getAsBoolean()) return null;
                    int n = in.read(out, pos, Math.min(64 * 1024, length - pos));
                    if (n < 0) throw new IOException("the connection was cut off");
                    pos += n;
                    fails = 0;
                    received.accept(n);
                }
                if (pos < length) continue;
                in.close(); // Closed but not disconnected, so the next request can reuse it.
                c = null;
            } catch (PickerException e) {
                throw e;
            } catch (IOException e) {
                if (pos == length) break;
                if (paused.getAsBoolean()) continue; // Losing Wi-Fi also cuts the connection.
                if (++fails > MAX_RETRIES) {
                    throw new PickerException("The connection kept failing (" + e.getMessage() + ").");
                }
                pause(Math.min(250L << fails, 30_000), stopped);
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return out;
    }

    private static void pause(long millis, BooleanSupplier stopped) throws IOException {
        long until = System.nanoTime() + millis * 1_000_000;
        while (System.nanoTime() < until && !stopped.getAsBoolean()) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PickerException("Interrupted.");
            }
        }
    }

    byte[] read(long start, int length) throws IOException {
        return fetch(start, length, () -> false, () -> false, n -> { });
    }
}
