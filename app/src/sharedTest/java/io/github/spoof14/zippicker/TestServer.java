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
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Serves one ZIP in ranges, and cuts long responses short to imitate a bad connection. */
class TestServer implements AutoCloseable {
    private static final int CUT = 300_000;
    static final byte[] RAW = new byte[700_000];
    static final byte[] TEXT = "hello world\n".repeat(200_000).getBytes(StandardCharsets.UTF_8);

    static {
        new Random(1).nextBytes(RAW);
    }

    private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    private final byte[] zip;

    TestServer(byte[] zip) throws IOException {
        this.zip = zip;
        Thread t = new Thread(() -> {
            while (!socket.isClosed()) {
                try (Socket s = socket.accept()) {
                    answer(s);
                } catch (IOException ignored) {
                    // The client went away, or the test ended.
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

    private static void add(ZipOutputStream z, String name, byte[] data) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(data);
        z.closeEntry();
    }

    String url(String path) {
        return "http://127.0.0.1:" + socket.getLocalPort() + path;
    }

    private void answer(Socket s) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
        String path = in.readLine().split(" ")[1], range = "", line;
        while ((line = in.readLine()) != null && !line.isEmpty()) {
            if (line.toLowerCase().startsWith("range: bytes=")) range = line.substring(13);
        }
        OutputStream out = s.getOutputStream();
        String end = "Connection: close\r\n\r\n";
        if (path.equals("/gone")) {
            write(out, "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n" + end);
        } else if (path.equals("/page")) {
            write(out, "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 0\r\n" + end);
        } else if (path.equals("/norange")) {
            write(out, "HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Length: 0\r\n" + end);
        } else if (path.equals("/moved")) {
            write(out, "HTTP/1.1 302 Found\r\nLocation: /x.zip\r\nContent-Length: 0\r\n" + end);
        } else {
            String[] r = range.split("-");
            int from = Integer.parseInt(r[0]), to = Integer.parseInt(r[1]), n = to - from + 1;
            write(out, "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes " + from + "-" + to + "/"
                    + zip.length + "\r\nContent-Length: " + n + "\r\n" + end);
            out.write(zip, from, Math.min(n, CUT));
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
