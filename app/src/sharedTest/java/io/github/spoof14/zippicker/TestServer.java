package io.github.spoof14.zippicker;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Serves one ZIP or several files in ranges, and cuts long responses short to imitate a bad connection. */
class TestServer implements AutoCloseable {
    static final byte[] RAW = new byte[700_000];
    static final byte[] TEXT = "hello world\n".repeat(200_000).getBytes(StandardCharsets.UTF_8);

    static {
        new Random(1).nextBytes(RAW);
    }

    private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    private final byte[] only;
    private final Map<String, byte[]> files;
    /** Responses are cut to this many bytes, and slowed down to one 64 KB block per delay. */
    volatile int cut = 300_000, delay;
    volatile boolean gone;
    final AtomicLong sent = new AtomicLong();
    final AtomicInteger open = new AtomicInteger(), mostOpen = new AtomicInteger();

    TestServer(byte[] zip) throws IOException {
        this(zip, null);
    }

    /** @param files by path, instead of one ZIP at every path */
    TestServer(Map<String, byte[]> files) throws IOException {
        this(null, files);
    }

    private TestServer(byte[] only, Map<String, byte[]> files) throws IOException {
        this.only = only;
        this.files = files;
        Thread t = new Thread(() -> {
            while (!socket.isClosed()) {
                try {
                    Socket s = socket.accept();
                    new Thread(() -> serve(s)).start();
                } catch (IOException ignored) {
                    // The test ended.
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    static byte[] sampleZip() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            add(z, "photos/raw.bin", RAW);
            add(z, "photos/notes.txt", TEXT);
            add(z, "../../evil.txt", new byte[]{1});
            add(z, "empty.txt", new byte[0]);
            add(z, "blåbær.txt", new byte[]{2});
        }
        return out.toByteArray();
    }

    static void add(ZipOutputStream z, String name, byte[] data) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(data);
        z.closeEntry();
    }

    String url(String path) {
        return "http://127.0.0.1:" + socket.getLocalPort() + path;
    }

    private void serve(Socket socket) {
        mostOpen.accumulateAndGet(open.incrementAndGet(), Math::max);
        try (Socket s = socket) {
            answer(s);
        } catch (IOException | InterruptedException ignored) {
            // The client went away.
        } finally {
            open.decrementAndGet();
        }
    }

    private void answer(Socket s) throws IOException, InterruptedException {
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
        String request = in.readLine();
        if (request == null) return; // Connected without asking for anything.
        String path = request.split(" ")[1], range = "", line;
        while ((line = in.readLine()) != null && !line.isEmpty()) {
            if (line.toLowerCase().startsWith("range: bytes=")) range = line.substring(13);
        }
        OutputStream out = s.getOutputStream();
        // Like many download sites, sends the same file whatever name follows this.
        byte[] zip = files == null ? only : files.get(path.startsWith("/any/") ? "/any/" : path);
        String end = "Connection: close\r\n\r\n";
        if (gone || path.equals("/gone")) {
            write(out, "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n" + end);
        } else if (path.equals("/page")) {
            write(out, "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 0\r\n" + end);
        } else if (path.equals("/norange")) {
            write(out, "HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Length: 0\r\n" + end);
        } else if (path.equals("/moved")) {
            write(out, "HTTP/1.1 302 Found\r\nLocation: /x.zip\r\nContent-Length: 0\r\n" + end);
        } else if (zip == null) {
            write(out, "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n" + end);
        } else if (range.isEmpty()) {
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: " + zip.length + "\r\n" + end);
            out.write(zip);
        } else {
            String[] r = range.split("-");
            int from = Integer.parseInt(r[0]), to = Math.min(Integer.parseInt(r[1]), zip.length - 1), n = to - from + 1;
            write(out, "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes " + from + "-" + to + "/"
                    + zip.length + (path.startsWith("/id") ? "\r\nContent-Disposition: attachment; "
                    + "filename=\"" + path.substring(3) + " file.rar\"" : "") + "\r\nContent-Length: " + n + "\r\n" + end);
            for (int at = 0, stop = Math.min(n, cut); at < stop; at += 65_536) {
                int block = Math.min(65_536, stop - at);
                out.write(zip, from + at, block);
                sent.addAndGet(block);
                if (delay > 0) Thread.sleep(delay);
            }
        }
        out.flush();
    }

    private static void write(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
