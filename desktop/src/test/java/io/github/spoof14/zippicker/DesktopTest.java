package io.github.spoof14.zippicker;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;

public class DesktopTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();
    private final HttpClient client = HttpClient.newHttpClient();
    private Desktop app;

    @Before
    public void start() throws Exception {
        app = new Desktop(tmp.getRoot(), 0, null);
    }

    @After
    public void stop() {
        app.server.stop(0);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    }

    private String token() throws Exception {
        return send(request("/")).body().split("\"X-Token\":\"")[1].split("\"")[0];
    }

    private HttpResponse<String> api(String token, String action, JSONObject body) throws Exception {
        return send(request("/api/" + action).header("X-Token", token)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
    }

    @Test
    public void downloadsThroughThePage() throws Exception {
        String token = token();
        assertEquals("null", api(token, "state", new JSONObject()).body());
        try (TestServer s = new TestServer(TestServer.sampleZip())) {
            HttpResponse<String> r = api(token, "open", new JSONObject().put("url", s.url("/gone")));
            assertEquals(400, r.statusCode());
            assertTrue(r.body(), r.body().contains("expired"));

            JSONObject zip = new JSONObject(
                    api(token, "open", new JSONObject().put("url", s.url("/x.zip"))).body());
            assertEquals(5, zip.getJSONArray("files").length());
            String chosen = new File(tmp.getRoot(), "chosen").getPath();
            assertEquals(chosen, new JSONObject(api(token, "folder",
                    new JSONObject().put("folder", chosen)).body()).getString("path"));
            api(token, "download", new JSONObject("{\"ids\":[0,1],\"connections\":4}"));
            JSONObject status;
            do {
                Thread.sleep(50);
                status = new JSONObject(api(token, "status", new JSONObject()).body());
            } while (status.getBoolean("running"));
            assertEquals(status.toString(), 2, status.getInt("done"));
        }
        assertArrayEquals(TestServer.RAW,
                Files.readAllBytes(new File(tmp.getRoot(), "photos/raw.bin").toPath()));
    }

    @Test
    public void refusesOtherWebsites() throws Exception {
        assertEquals(403, api("wrong", "state", new JSONObject()).statusCode());
        java.net.Socket s = new java.net.Socket("127.0.0.1", app.port());
        s.getOutputStream().write("GET / HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n"
                .getBytes());
        String answer = new String(s.getInputStream().readAllBytes());
        s.close();
        assertTrue(answer, answer.startsWith("HTTP/1.1 403"));
    }
}
