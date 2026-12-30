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
import java.net.URISyntaxException;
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
            // After an update, the new version answers with a new token.
            window.awaitRestart=async()=>{for(let i=0;i<90;i++){await new Promise(r=>setTimeout(r,1000));
             try{const t=await(await fetch("/")).text();if(t.includes("X-Token")&&!t.includes("%<s")){location.reload();return new Promise(()=>{})}}catch(e){}}
             throw Error("Zip Picker didn't restart. Start it again, then reload this page.")};
            </script>
            """;

    final HttpServer server;
    final Api api;
    private final String token = new BigInteger(160, new SecureRandom()).toString(36);
    private final List<String> hosts;

    Desktop(File root, int port, Api.Installer installer) throws IOException {
        findTorrentLibrary();
        api = new Api(new Picker(root), true, null,
                System.getProperty("jpackage.app-version", ""), installer, null);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        hosts = List.of("127.0.0.1:" + port(), "localhost:" + port());
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
    }

    /** Tells libtorrent4j where its native part is: next to this app's jar. */
    static void findTorrentLibrary() {
        try {
            String dir = System.getProperty("zippicker.natives");
            File[] files = (dir != null ? new File(dir) : new File(Desktop.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()).getParentFile())
                    .listFiles((d, name) -> name.matches(".*torrent4j\\.(dll|so)"));
            if (files != null && files.length > 0) {
                System.setProperty("libtorrent4j.jni.path", files[0].getAbsolutePath());
            }
        } catch (URISyntaxException e) {
            // Only torrents won't work.
        }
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

    private static String option(String[] args, String name) {
        return Arrays.stream(args).filter(a -> a.startsWith(name + "=")).findFirst()
                .map(a -> a.substring(name.length() + 1)).orElse(null);
    }

    /**
     * Options: --no-browser, and a folder to save to instead of Downloads/ZipPicker. For tests,
     * --releases=URL says where to look for updates. The others are used by DesktopUpdate.
     */
    public static void main(String[] args) throws Exception {
        if (option(args, "--finish-update") != null) {
            DesktopUpdate.finish(new File(option(args, "--finish-update")).toPath(),
                    Long.parseLong(option(args, "--pid")), args);
            return;
        }
        if (option(args, "--cleanup") != null) DesktopUpdate.cleanUp(option(args, "--cleanup"));
        String releases = option(args, "--releases");
        boolean canUpdate = System.getProperty("jpackage.app-path") != null
                && (File.separatorChar == '\\' || releases != null);
        Api.Installer installer = canUpdate ? new DesktopUpdate(args) : null;
        boolean browser = !Arrays.asList(args).contains("--no-browser");
        File root = Arrays.stream(args).filter(a -> !a.startsWith("--")).findFirst().map(File::new)
                .orElse(new File(System.getProperty("user.home"), "Downloads/ZipPicker"))
                .getAbsoluteFile();
        Desktop app;
        try {
            app = new Desktop(root, PORT, installer);
        } catch (BindException e) {
            if (alreadyRunning()) {
                show(PORT, browser);
                return;
            }
            app = new Desktop(root, 0, installer); // Another program uses the port, so take any free one.
        }
        if (releases != null) app.api.releases = releases;
        show(app.port(), browser);
        System.out.println("Files are saved to " + root);
        System.out.println("Keep this window open while you use it. Close it to quit.");
    }
}
