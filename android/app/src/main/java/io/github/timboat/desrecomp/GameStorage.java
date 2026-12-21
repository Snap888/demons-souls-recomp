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

    static void migrateGame(Context c) throws IOException {
        File external = c.getExternalFilesDir(null);
        File source = GameLibrary.gameDir(c);
        File target = new File(privateRoot(c), "game");
        if (!new File(source, "PS3_GAME/USRDIR/EBOOT.elf").isFile())
            throw new IOException("Original game folder is missing: " + source);

        long required = treeBytes(source);
        if (external != null) {
            for (String name : new String[] {"hdd0", "hdd1", "no_flash", "gamedata", "cache",
                    "game_bossrush", "bossrush"}) {
                File f = new File(external, name);
                if (f.isDirectory()) required += treeBytes(f);
            }
        }
        StatFs stat = new StatFs(c.getFilesDir().getAbsolutePath());
        long available = stat.getAvailableBytes();
        if (available < required + 512L * 1024L * 1024L)
            throw new IOException("Not enough private storage. Need about "
                    + ((required + 512L * 1024L * 1024L) / (1024L * 1024L))
                    + " MB including safety margin; available "
                    + (available / (1024L * 1024L)) + " MB.");

        copyTree(source, target);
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
