package io.github.spoof14.zippicker;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A file on a web server, read in byte ranges. */
class Remote {
    interface Sink {
        void accept(byte[] data, int length) throws IOException;
    }

    /** A failure while saving to the device, which reconnecting won't fix. */
    private static class SinkException extends RuntimeException {
        SinkException(IOException cause) {
            super(cause);
        }
    }

    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");
    private static final int MAX_RETRIES = 6;

    private final String url;
    private long size = -1;

    Remote(String url) throws IOException {
        if (!url.matches("(?i)https?://.+")) {
            throw new PickerException("The link must start with http:// or https://");
        }
        this.url = url;
        open(0, 0).disconnect();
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
            throw new PickerException("The server refused the link (HTTP " + code + "). It may have "
                    + "expired: get a fresh download link and open it again.");
        }
        if (code == 416) {
            throw new PickerException("The file is empty or has changed on the server.");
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
            throw new PickerException("The file changed on the server. Open the link again.");
        }
        size = total;
    }

    /**
     * Sends exactly {@code length} bytes to the sink, reconnecting where a connection drops.
     * Returns early only if {@code stopped} says so.
     */
    void stream(long start, long length, BooleanSupplier stopped, Sink sink) throws IOException {
        long pos = start, end = start + length;
        int fails = 0;
        byte[] buf = new byte[64 * 1024];
        while (pos < end && !stopped.getAsBoolean()) {
            HttpURLConnection c = null;
            try {
                c = open(pos, end - 1);
                InputStream in = c.getInputStream();
                while (pos < end && !stopped.getAsBoolean()) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, end - pos));
                    if (n < 0) throw new IOException("the connection was cut off");
                    try {
                        sink.accept(buf, n);
                    } catch (IOException e) {
                        throw new SinkException(e);
                    }
                    pos += n;
                    fails = 0;
                }
            } catch (SinkException e) {
                throw (IOException) e.getCause();
            } catch (PickerException e) {
                throw e;
            } catch (IOException e) {
                if (++fails > MAX_RETRIES) {
                    throw new PickerException("The connection kept failing (" + e.getMessage() + ").");
                }
                pause(Math.min(1000L << fails, 30_000), stopped);
            } finally {
                if (c != null) c.disconnect();
            }
        }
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
        if (start < 0 || start + length > size) {
            throw new PickerException("The ZIP is damaged.");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(length);
        stream(start, length, () -> false, (data, n) -> out.write(data, 0, n));
        return out.toByteArray();
    }
}
