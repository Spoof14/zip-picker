package io.github.spoof14.zippicker;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.BindException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;

/** Runs Zip Picker on a computer: a small local server, with the page shown in the browser. */
class Desktop {
    private static final int PORT = 8765;

    /** Stands in for the bridge that the Android app gives the page. */
    private static final String BRIDGE = """
            <script>window.Native={call:(id,action,body)=>fetch("/api/"+action,
             {method:"POST",headers:{"X-Token":"%s"},body}).then(async r=>reply(id,r.ok,await r.text()))
             .catch(()=>reply(id,false,JSON.stringify("Zip Picker isn't running. Start it again, then reload this page.")))};
            </script>
            """;

    final HttpServer server;
    private final Api api;
    private final String token = new BigInteger(160, new SecureRandom()).toString(36);
    private final List<String> hosts;

    Desktop(File root, int port) throws IOException {
        api = new Api(new Picker(root), true, null,
                System.getProperty("jpackage.app-version", ""));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        hosts = List.of("127.0.0.1:" + port(), "localhost:" + port());
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            String path = x.getRequestURI().getPath();
            // The Host check and token stop other websites from controlling this app.
            if (!hosts.contains(x.getRequestHeaders().getFirst("Host"))) {
                send(x, 403, "text/plain", "Forbidden");
            } else if (path.equals("/") && x.getRequestMethod().equals("GET")) {
                send(x, 200, "text/html; charset=utf-8", page());
            } else if (path.startsWith("/api/") && x.getRequestMethod().equals("POST")) {
                if (!token.equals(x.getRequestHeaders().getFirst("X-Token"))) {
                    send(x, 403, "application/json",
                            JSONObject.quote("Zip Picker was restarted. Reload this page."));
                    return;
                }
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int code = 200;
                String answer;
                try {
                    answer = api.handle(path.substring(5), body);
                } catch (Exception e) {
                    code = 400;
                    answer = Api.error(e);
                }
                send(x, code, "application/json", answer);
            } else {
                send(x, 404, "text/plain", "Not found");
            }
        }
    }

    private String page() throws IOException {
        try (InputStream in = Desktop.class.getResourceAsStream("/index.html")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("default-src 'none';", "default-src 'none'; connect-src 'self';")
                    .replace("</head>", String.format(BRIDGE, token) + "</head>");
        }
    }

    private static void send(HttpExchange x, int code, String type, String text) throws IOException {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type);
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("X-Frame-Options", "DENY");
        x.sendResponseHeaders(code, data.length);
        x.getResponseBody().write(data);
    }

    private static boolean alreadyRunning() {
        try {
            HttpURLConnection c = (HttpURLConnection)
                    new URL("http://127.0.0.1:" + PORT + "/").openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(2000);
            try (InputStream in = c.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                        .contains("<title>Zip Picker</title>");
            }
        } catch (IOException e) {
            return false;
        }
    }

    private static void show(int port, boolean browser) {
        String url = "http://127.0.0.1:" + port;
        System.out.println("Zip Picker is running at " + url);
        if (!browser) return;
        String os = System.getProperty("os.name").toLowerCase();
        try {
            if (os.contains("win")) {
                new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
            } else {
                new ProcessBuilder(os.contains("mac") ? "open" : "xdg-open", url).start();
            }
        } catch (IOException e) {
            System.out.println("Open that address in your browser.");
        }
    }

    /** Options: --no-browser, and a folder to save to instead of Downloads/ZipPicker. */
    public static void main(String[] args) throws IOException {
        boolean browser = !Arrays.asList(args).contains("--no-browser");
        File root = Arrays.stream(args).filter(a -> !a.startsWith("--")).findFirst().map(File::new)
                .orElse(new File(System.getProperty("user.home"), "Downloads/ZipPicker"))
                .getAbsoluteFile();
        Desktop app;
        try {
            app = new Desktop(root, PORT);
        } catch (BindException e) {
            if (alreadyRunning()) {
                show(PORT, browser);
                return;
            }
            app = new Desktop(root, 0); // Another program uses the port, so take any free one.
        }
        show(app.port(), browser);
        System.out.println("Files are saved to " + root);
        System.out.println("Keep this window open while you use it. Close it to quit.");
    }
}
