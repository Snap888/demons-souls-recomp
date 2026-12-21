package io.github.timboat.desrecomp;

import android.content.Context;
import android.os.StatFs;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/** Resumable, non-destructive migration of the game and its writable data into app-private storage. */
final class GameStorage {
    private GameStorage() {}

    static File privateRoot(Context c) { return c.getFilesDir(); }
    static File sharedRoot() { return new File("/sdcard/DemonsSoulsRecomp"); }

    static boolean isPrivateSelected(Context c) {
        File external = c.getExternalFilesDir(null);
        return external != null && "private".equals(
                LauncherActivity.readIni(new File(external, "launcher.ini")).get("DES_STORAGE"));
    }

    static boolean isMigrationComplete(Context c) {
        return new File(c.getFilesDir(), ".private_game_migration_complete").isFile()
                && new File(c.getFilesDir(), "game/PS3_GAME/USRDIR/EBOOT.elf").isFile();
    }

    static void migrateGame(Context c) throws IOException {
        File external = c.getExternalFilesDir(null);
        File target = new File(privateRoot(c), "game");
        File eboot = new File(target, "PS3_GAME/USRDIR/EBOOT.elf");
        boolean gameAlreadyPrivate = eboot.isFile();
        File source = gameAlreadyPrivate ? target : GameLibrary.gameDir(c);
        if (!new File(source, "PS3_GAME/USRDIR/EBOOT.elf").isFile())
            throw new IOException("Original game folder is missing: " + source);

        long required = gameAlreadyPrivate ? 0 : treeBytesToCopy(source, target);
        if (external != null) {
            for (String name : new String[] {"hdd0", "hdd1", "no_flash", "gamedata", "cache",
                    "game_bossrush", "bossrush", "input.toml"}) {
                File from = new File(external, name);
                if (from.isDirectory() || from.isFile())
                    required += treeBytesToCopy(from, new File(privateRoot(c), name));
            }
        }
        StatFs stat = new StatFs(c.getFilesDir().getAbsolutePath());
        long available = stat.getAvailableBytes();
        if (available < required + 512L * 1024L * 1024L)
            throw new IOException("Not enough private storage. Need about "
                    + ((required + 512L * 1024L * 1024L) / (1024L * 1024L))
                    + " MB including safety margin; available "
                    + (available / (1024L * 1024L)) + " MB.");

        benchmarkStorage(c);
        if (!gameAlreadyPrivate) copyTree(source, target);
        if (!new File(target, "PS3_GAME/USRDIR/EBOOT.elf").isFile())
            throw new IOException("Game copy did not pass the EBOOT check");

        if (external != null) {
            for (String name : new String[] {"hdd0", "hdd1", "no_flash", "gamedata", "cache",
                    "game_bossrush", "bossrush", "input.toml"}) {
                File from = new File(external, name);
                if (from.isDirectory()) copyTree(from, new File(privateRoot(c), name));
                else if (from.isFile()) copyFile(from, new File(privateRoot(c), name));
            }
        }
        File marker = new File(c.getFilesDir(), ".private_game_migration_complete");
        try (FileOutputStream out = new FileOutputStream(marker)) {
            out.write("v1\n".getBytes("UTF-8"));
            out.getFD().sync();
        }
    }

    /** Sequential read/write comparison between app-specific external and private storage. */
    private static void benchmarkStorage(Context c) {
        File external = c.getExternalFilesDir(null);
        if (external == null) return;
        final int chunk = 1024 * 1024, chunks = 16;
        byte[] data = new byte[chunk];
        for (int i = 0; i < data.length; i++) data[i] = (byte)(i * 31 + 7);
        try {
            double[] ext = benchmarkOne(external, data, chunks);
            double[] priv = benchmarkOne(c.getFilesDir(), data, chunks);
            String report = String.format(java.util.Locale.US,
                    "storage benchmark (16 MiB sequential): Android/data write=%.1f MB/s read=%.1f MB/s; private write=%.1f MB/s read=%.1f MB/s",
                    ext[0], ext[1], priv[0], priv[1]);
            android.util.Log.i("DeSStorageBench", report);
            File logs = new File(external, "logs");
            if (!logs.isDirectory()) logs.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(logs, "storage_benchmark.txt"), true)) {
                out.write((report + System.lineSeparator()).getBytes("UTF-8"));
                out.getFD().sync();
            }
        } catch (Exception e) {
            android.util.Log.w("DeSStorageBench", "benchmark failed: " + e.getMessage());
        }
    }

    private static double[] benchmarkOne(File dir, byte[] data, int chunks) throws IOException {
        File file = new File(dir, ".des_storage_benchmark.tmp");
        long t0 = System.nanoTime();
        try (FileOutputStream out = new FileOutputStream(file)) {
            for (int i = 0; i < chunks; i++) out.write(data);
            out.getFD().sync();
        }
        long writeNs = Math.max(1, System.nanoTime() - t0);
        long checksum = 0;
        t0 = System.nanoTime();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] b = new byte[data.length];
            for (int n; (n = in.read(b)) >= 0;) {
                for (int i = 0; i < n; i += 4096) checksum += b[i];
            }
        }
        long readNs = Math.max(1, System.nanoTime() - t0);
        file.delete();
        if (checksum == Long.MIN_VALUE) android.util.Log.d("DeSStorageBench", "unreachable checksum");
        double mb = chunks;
        return new double[] { mb * 1e9 / writeNs, mb * 1e9 / readNs };
    }

    private static long treeBytesToCopy(File from, File to) throws IOException {
        if (from.isFile()) {
            return to.isFile() && to.length() == from.length() && to.lastModified() == from.lastModified()
                    ? 0 : from.length();
        }
        if (!from.isDirectory()) return 0;
        File[] children = from.listFiles();
        if (children == null) throw new IOException("Cannot list " + from);
        long sum = 0;
        for (File child : children) sum += treeBytesToCopy(child, new File(to, child.getName()));
        return sum;
    }

    private static long treeBytes(File f) throws IOException {
        if (f.isFile()) return f.length();
        if (!f.isDirectory()) return 0;
        File[] children = f.listFiles();
        if (children == null) throw new IOException("Cannot list " + f);
        long sum = 0;
        for (File child : children) sum += treeBytes(child);
        return sum;
    }

    private static void copyTree(File from, File to) throws IOException {
        if (from.isDirectory()) {
            if (!to.isDirectory() && !to.mkdirs()) throw new IOException("Cannot create " + to);
            File[] children = from.listFiles();
            if (children == null) throw new IOException("Cannot list " + from);
            for (File child : children) copyTree(child, new File(to, child.getName()));
            return;
        }
        if (from.isFile()) copyFile(from, to);
    }

    private static void copyFile(File from, File to) throws IOException {
        if (to.isFile() && to.length() == from.length() && to.lastModified() == from.lastModified()) return;
        File parent = to.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new IOException("Cannot create " + parent);
        File tmp = new File(to.getPath() + ".copying");
        try (FileInputStream in = new FileInputStream(from); FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] b = new byte[1024 * 1024];
            for (int n; (n = in.read(b)) > 0;) out.write(b, 0, n);
            out.getFD().sync();
        }
        if (!tmp.renameTo(to)) { tmp.delete(); throw new IOException("Cannot finalize " + to); }
        to.setLastModified(from.lastModified());
    }
}
