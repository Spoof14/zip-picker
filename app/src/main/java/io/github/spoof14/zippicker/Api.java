package io.github.spoof14.zippicker;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.function.BooleanSupplier;

/** Answers requests from the page in assets/index.html. Shared by the Android and desktop apps. */
class Api {
    /** Replaces this app with a newer version. */
    interface Installer {
        /** The name of the file in the release that this can install. */
        String assetName();

        void install(byte[] data) throws Exception;
    }

    /** Where to read about the newest release. Only changed in tests. */
    String releases = "https://api.github.com/repos/Spoof14/zip-picker/releases/latest";
    /** Null where the user has to update by hand. */
    private final Installer installer;
    /**
     * Keeps the page's settings and unfinished download. Null where the page's own storage is enough:
     * on Android that is written with a delay, and lost if the app is ended right after.
     */
    private final File stateFile;
    private final Picker picker;
    /** Whether files can go anywhere, or only inside Downloads, as on Android. */
    private final boolean anyFolder;
    /** Tells whether mobile data is in use, or null where that doesn't apply. */
    private final BooleanSupplier metered;
    /** This app's version, such as 1.0.12, or empty if unknown. */
    private final String version;

    Api(Picker picker, boolean anyFolder, BooleanSupplier metered, String version,
        Installer installer, File stateFile) {
        this.picker = picker;
        this.anyFolder = anyFolder;
        this.metered = metered;
        this.version = version;
        this.installer = installer;
        this.stateFile = stateFile;
    }

    /** Does what the page asked for, and returns the answer as JSON. */
    String handle(String action, String body) throws Exception {
        return String.valueOf(answer(action, new JSONObject(body)));
    }

    static String error(Exception e) {
        return JSONObject.quote(e instanceof PickerException
                ? e.getMessage() : "Couldn't do that: " + e.getMessage());
    }

    private Object answer(String action, JSONObject body) throws Exception {
        switch (action) {
            case "open":
                String torrent = body.optString("torrent");
                picker.open(body.getString("url"),
                        torrent.isEmpty() ? null : Base64.getDecoder().decode(torrent));
                return describe();
            case "look":
                Picker.Options now = options(body);
                picker.look(body.getInt("id"), now);
                picker.job().paused = now.wifiOnly && metered.getAsBoolean();
                return null;
            case "everything":
                Picker.Options all = options(body);
                picker.startAll(all, all.wifiOnly && metered.getAsBoolean());
                return null;
            case "leave":
                picker.leave();
                return describe();
            case "state":
                return picker.entries() == null ? null : describe();
            case "update":
                return update();
            case "install":
                install();
                return null;
            case "load":
                return load();
            case "save":
                save(body);
                return null;
            case "folder":
                return new JSONObject().put("path", describe(folder(body.optString("folder"))))
                        .put("any", anyFolder).put("wifi", metered != null);
            case "download":
                Picker.Options o = options(body);
                picker.start(ids(body), o, o.wifiOnly && metered.getAsBoolean());
                return null;
            case "check":
                picker.check(ids(body), options(body));
                return null;
            case "adjust":
                Picker.Job j = picker.job();
                if (j != null && j.running && !j.checking) {
                    j.setConnections(body.getInt("connections"));
                    j.speedLimit = body.optLong("speedLimit");
                    j.share = body.optBoolean("share");
                    j.wifiOnly = metered != null && body.optBoolean("wifiOnly");
                    j.paused = j.wifiOnly && metered.getAsBoolean();
                }
                return null;
            case "stop":
                picker.stop();
                return null;
            case "status":
                return status(body.optInt("from", -1));
            default:
                throw new IllegalArgumentException(action);
        }
    }

    private static List<Integer> ids(JSONObject body) throws JSONException {
        JSONArray a = body.getJSONArray("ids");
        List<Integer> ids = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) ids.add(a.getInt(i));
        return ids;
    }

    private Picker.Options options(JSONObject body) throws JSONException, PickerException {
        Picker.Options o = new Picker.Options();
        o.connections = body.getInt("connections");
        o.folder = folder(body.optString("folder"));
        o.flat = body.optBoolean("flat");
        o.wifiOnly = metered != null && body.optBoolean("wifiOnly");
        o.speedLimit = body.optLong("speedLimit");
        o.share = body.optBoolean("share");
        return o;
    }

    /** Reads about the newest release. Returns it if it's newer than this version, or else null. */
    private JSONObject newerRelease() throws Exception {
        if (version.isEmpty()) return null;
        HttpURLConnection c = (HttpURLConnection) new URL(releases).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(10_000);
        c.setRequestProperty("User-Agent", "ZipPicker/1.0");
        try (Scanner in = new Scanner(c.getInputStream(), "UTF-8").useDelimiter("\\A")) {
            JSONObject release = new JSONObject(in.next());
            return newer(number(release), version) ? release : null;
        }
    }

    private static String number(JSONObject release) throws JSONException {
        return release.getString("tag_name").replaceFirst("^v", "");
    }

    private JSONObject update() {
        try {
            JSONObject release = newerRelease();
            return release == null ? null : new JSONObject().put("version", number(release))
                    .put("install", installer != null);
        } catch (Exception e) {
            return null; // Offline, for example. It's checked again next time.
        }
    }

    /** Downloads the newest version, checks that it arrived intact, and starts installing it. */
    private void install() throws Exception {
        JSONObject release = newerRelease();
        if (release == null) throw new PickerException("You already have the newest version.");
        JSONArray assets = release.getJSONArray("assets");
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i);
            if (!asset.getString("name").equals(installer.assetName())) continue;
            Remote remote = new Remote(asset.getString("browser_download_url"));
            byte[] data = remote.read(0, Math.toIntExact(remote.size()));
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            String digest = String.format("sha256:%064x", new BigInteger(1, hash));
            if (!digest.equals(asset.getString("digest"))) {
                throw new PickerException("The update arrived damaged. Try again.");
            }
            installer.install(data);
            return;
        }
        throw new PickerException("The new version isn't ready yet. Try again in a few minutes.");
    }

    static boolean newer(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.min(x.length, y.length); i++) {
            int order = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (order != 0) return order > 0;
        }
        return x.length > y.length;
    }

    private synchronized Object load() throws IOException {
        if (stateFile == null || !stateFile.exists()) return null;
        try {
            return new JSONObject(new String(Files.readAllBytes(stateFile.toPath()),
                    StandardCharsets.UTF_8));
        } catch (JSONException e) {
            return null;
        }
    }

    private synchronized void save(JSONObject state) throws IOException {
        if (stateFile == null) return;
        // Written next to the old one first, so that there is always a complete file.
        File temp = new File(stateFile.getPath() + ".tmp");
        Files.write(temp.toPath(), state.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(temp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Turns what the user typed into a folder. Plain names are inside Downloads. */
    private File folder(String typed) throws PickerException {
        String name = typed.trim();
        if (name.isEmpty()) return picker.root;
        if (anyFolder && new File(name).isAbsolute()) return new File(name);
        return Picker.safePath(picker.root.getParentFile(), name.replace('\\', '/'));
    }

    private String describe(File folder) {
        File downloads = picker.root.getParentFile();
        return anyFolder ? folder.getPath()
                : downloads.getName() + folder.getPath().substring(downloads.getPath().length());
    }

    private static JSONObject describe(ZipIndex.Entry e) throws JSONException {
        return new JSONObject().put("name", e.name).put("size", e.size).put("packed", e.packed)
                .put("ok", e.supported());
    }

    private JSONObject describe() throws JSONException {
        JSONArray files = new JSONArray();
        Map<ZipIndex.Entry, ?> rars = picker.rars();
        boolean solid = false;
        for (ZipIndex.Entry e : picker.entries()) {
            files.put(describe(e).put("rar", rars.containsKey(e) ? true : null));
            solid |= e instanceof Rar.Item && ((Rar.Item) e).solid;
        }
        byte[] torrent = picker.torrentData();
        return new JSONObject().put("url", picker.url()).put("size", picker.zipSize())
                .put("rar", picker.rarName()).put("unlisted", picker.unlisted())
                .put("web", picker.webName()).put("partial", picker.partial()).put("solid", solid)
                .put("files", files).put("torrent", torrent == null ? null
                        : Base64.getEncoder().encodeToString(torrent));
    }

    /** @param from how many files in a RAR the page knows already, or -1 if it doesn't ask */
    private JSONObject status(int from) throws JSONException {
        Picker.Job j = picker.job();
        if (j == null) return null;
        JSONArray found = null;
        if (j.in != null && from >= 0) {
            found = new JSONArray();
            List<Rar.Item> items = j.in.items();
            // Not too many at once, to keep the answer small.
            for (int i = from; i < Math.min(items.size(), from + 2000); i++) {
                found.put(describe(items.get(i)));
            }
        }
        return new JSONObject().put("found", found).put("everything", j.everything)
                .put("searched", j.in == null || j.in.complete() ? 1 : j.in.searched)
                .put("note", j.note).put("running", j.running).put("stop", j.stop).put("paused", j.paused)
                .put("active", new JSONArray(j.active)).put("bytes", j.bytes.get())
                .put("received", j.received.get()).put("total", j.total)
                .put("files", j.files).put("done", j.done.get()).put("skipped", j.skipped)
                .put("phase", j.phase).put("checking", j.checking)
                .put("looking", j.looking).put("sizeOnly", j.sizeOnly).put("damaged", new JSONArray(j.damaged))
                .put("missing", new JSONArray(j.missing))
                .put("errors", new JSONArray(j.errors)).put("elapsed", j.seconds());
    }
}
