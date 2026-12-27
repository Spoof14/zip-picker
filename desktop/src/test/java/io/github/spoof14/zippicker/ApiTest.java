package io.github.spoof14.zippicker;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

public class ApiTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static String folder(boolean anyFolder, String typed) throws Exception {
        Api api = new Api(new Picker(new File("/sd/Download/ZipPicker")), anyFolder, null, "", null, null);
        String path = new JSONObject(api.handle("folder", new JSONObject().put("folder", typed)
                .toString())).getString("path");
        return path.replace('\\', '/');
    }

    @Test
    public void androidFoldersStayInsideDownload() throws Exception {
        assertEquals("Download/ZipPicker", folder(false, " "));
        assertEquals("Download/Games/New", folder(false, "Games\\New"));
        assertEquals("Download/etc", folder(false, "/../etc"));
    }

    @Test
    public void comparesVersionsAsNumbers() {
        assertEquals(true, Api.newer("1.0.10", "1.0.9"));
        assertEquals(false, Api.newer("1.0.9", "1.0.10"));
        assertEquals(false, Api.newer("1.0.9", "1.0.9"));
    }

    @Test
    public void remembersStateInAFile() throws Exception {
        File file = new File(tmp.getRoot(), "state.json");
        Api api = new Api(new Picker(tmp.getRoot()), false, null, "", null, file);
        assertEquals("null", api.handle("load", "{}"));
        api.handle("save", "{\"unfinished\":{\"names\":[\"old\"]}}");
        api.handle("save", "{\"unfinished\":{\"names\":[\"blåbær\"]}}");
        Api restarted = new Api(new Picker(tmp.getRoot()), false, null, "", null, file);
        assertEquals("{\"unfinished\":{\"names\":[\"blåbær\"]}}", restarted.handle("load", "{}"));
    }

    @Test
    public void computersCanSaveAnywhere() throws Exception {
        String full = new File("/elsewhere").getAbsolutePath();
        assertEquals(full.replace('\\', '/'), folder(true, full));
        assertEquals("/sd/Download/Games", folder(true, "Games"));
    }
}
