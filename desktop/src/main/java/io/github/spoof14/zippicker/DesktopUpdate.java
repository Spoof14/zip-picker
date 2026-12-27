package io.github.spoof14.zippicker;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Updates the packaged desktop app. A running program can't replace its own files on Windows, so:
 * 1. this version unpacks the new one to a temporary folder, starts it there, and quits;
 * 2. the new one copies itself over the old one, starts that copy, and quits;
 * 3. the copy deletes the temporary folder.
 */
class DesktopUpdate implements Api.Installer {
    private static final String TEMP = "ZipPicker-update";

    private final String[] args;

    DesktopUpdate(String[] args) {
        this.args = args;
    }

    @Override
    public String assetName() {
        return "zip-picker-windows.zip";
    }

    private static Path program() {
        return Path.of(System.getProperty("jpackage.app-path"));
    }

    /** The app's own folder. On Linux, where this is only tested, the program is in bin. */
    private static Path home() {
        Path dir = program().getParent();
        return dir.endsWith("bin") ? dir.getParent() : dir;
    }

    @Override
    public void install(byte[] zip) throws IOException {
        Path home = home();
        try {
            Files.delete(Files.createTempFile(home, "update", null));
        } catch (IOException e) {
            throw new PickerException("Can't change the folder " + home
                    + ". Move Zip Picker to another folder, or update it by hand.");
        }
        Path temp = Files.createTempDirectory(TEMP);
        unzip(zip, temp);
        Path unpacked = temp.resolve("ZipPicker");
        List<String> command = new ArrayList<>(List.of(
                unpacked.resolve(home.relativize(program())).toString(),
                "--finish-update=" + home, "--pid=" + ProcessHandle.current().pid()));
        command.addAll(plainArguments(args));
        start(command);
        new Thread(() -> {
            pause(500); // Lets the page get its answer.
            System.exit(0);
        }).start();
    }

    /** Runs in the new version, from the temporary folder. */
    static void finish(Path target, long oldProcess, String[] args) throws Exception {
        ProcessHandle.of(oldProcess).ifPresent(p -> {
            try {
                p.onExit().get(60, TimeUnit.SECONDS);
            } catch (Exception e) {
                System.out.println("The old version is still running.");
            }
        });
        Path source = home();
        List<Path> parts;
        try (Stream<Path> list = Files.list(source)) {
            parts = list.map(Path::getFileName).toList();
        }
        List<Path> moved = new ArrayList<>();
        try {
            for (Path part : parts) {
                if (!Files.exists(target.resolve(part))) continue;
                moveWhenFree(target.resolve(part), old(target, part));
                moved.add(part);
            }
            for (Path part : parts) copy(source.resolve(part), target.resolve(part));
            for (Path part : moved) delete(old(target, part));
            System.out.println("Zip Picker was updated.");
        } catch (IOException e) {
            System.out.println("The update failed, so the old version was kept: " + e);
            for (Path part : moved) {
                delete(target.resolve(part));
                Files.move(old(target, part), target.resolve(part));
            }
        }
        List<String> command = new ArrayList<>(List.of(
                target.resolve(source.relativize(program())).toString(),
                "--cleanup=" + source.getParent()));
        command.addAll(plainArguments(args));
        if (!command.contains("--no-browser")) command.add("--no-browser"); // The page is still open.
        start(command);
    }

    private static Path old(Path target, Path part) {
        return target.resolve(part + ".old");
    }

    static void cleanUp(String folder) {
        Path temp = Path.of(folder).toAbsolutePath().normalize();
        // Never deletes anything but what install() made.
        if (!temp.getFileName().toString().startsWith(TEMP)
                || !temp.getParent().equals(Path.of(System.getProperty("java.io.tmpdir"))
                .toAbsolutePath().normalize())) {
            return;
        }
        Thread t = new Thread(() -> {
            for (int i = 0; i < 20 && Files.exists(temp); i++) {
                pause(1000);
                try {
                    delete(temp);
                } catch (IOException ignored) {
                    // The program in it is still closing.
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static List<String> plainArguments(String[] args) {
        return Arrays.stream(args).filter(a -> !a.startsWith("--finish-update=")
                && !a.startsWith("--pid=") && !a.startsWith("--cleanup=")).toList();
    }

    private static void start(List<String> command) throws IOException {
        ProcessBuilder b = new ProcessBuilder(command).inheritIO();
        // Left over from this app's own launcher, and would confuse the next one.
        b.environment().keySet().removeIf(k -> k.toUpperCase().startsWith("_JPACKAGE"));
        b.start();
    }

    private static void unzip(byte[] zip, Path to) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                Path p = to.resolve(e.getName()).normalize();
                if (!p.startsWith(to)) throw new PickerException("The update is damaged.");
                if (e.isDirectory()) {
                    Files.createDirectories(p);
                } else {
                    Files.createDirectories(p.getParent());
                    Files.copy(in, p);
                    if (File.separatorChar == '/') p.toFile().setExecutable(true);
                }
            }
        }
    }

    /** Windows keeps a program's files locked for a moment after it has quit. */
    private static void moveWhenFree(Path from, Path to) throws IOException {
        delete(to);
        for (int i = 0; ; i++) {
            try {
                Files.move(from, to);
                return;
            } catch (IOException e) {
                if (i == 60) throw e;
                pause(500);
            }
        }
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                Files.copy(p, to.resolve(from.relativize(p).toString()),
                        StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    private static void delete(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (Stream<Path> files = Files.walk(path)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
                p.toFile().setWritable(true); // Java's own files are read-only.
                Files.delete(p);
            }
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
