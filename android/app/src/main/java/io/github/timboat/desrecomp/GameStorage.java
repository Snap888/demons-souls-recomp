package io.github.timboat.desrecomp;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/** Safe, resumable copy of the user's disc files into app-private storage. */
final class GameStorage {
    private GameStorage() {}

    static File privateRoot(Context c) { return c.getFilesDir(); }
    static File sharedRoot() { return new File("/sdcard/DemonsSoulsRecomp"); }

    static boolean isPrivateSelected(Context c) {
        return "private".equals(LauncherActivity.readIni(new File(c.getExternalFilesDir(null), "launcher.ini"))
                .get("DES_STORAGE"));
    }

    static void migrateGame(Context c) throws IOException {
        File source = GameLibrary.gameDir(c);
        File target = new File(privateRoot(c), "game");
        File marker = new File(target, "PS3_GAME/USRDIR/EBOOT.elf");
        if (marker.isFile()) return;
        if (!new File(source, "PS3_GAME/USRDIR/EBOOT.elf").isFile())
            throw new IOException("Original game folder is missing: " + source);
        copyTree(source, target);
        if (!new File(target, "PS3_GAME/USRDIR/EBOOT.elf").isFile())
            throw new IOException("Game copy did not pass the EBOOT check");
        // Optional add-ons and their saves remain separate from the disc image.
        File external = c.getExternalFilesDir(null);
        copyIfPresent(new File(external, "game_bossrush"), new File(privateRoot(c), "game_bossrush"));
        copyIfPresent(new File(external, "bossrush"), new File(privateRoot(c), "bossrush"));
    }

    private static void copyIfPresent(File from, File to) throws IOException {
        if (from.isDirectory() && !to.exists()) copyTree(from, to);
    }

    private static void copyTree(File from, File to) throws IOException {
        if (from.isDirectory()) {
            if (!to.isDirectory() && !to.mkdirs()) throw new IOException("Cannot create " + to);
            File[] children = from.listFiles();
            if (children == null) throw new IOException("Cannot list " + from);
            for (File child : children) copyTree(child, new File(to, child.getName()));
            return;
        }
        if (!from.isFile()) return;
        if (to.isFile() && to.length() == from.length() && to.lastModified() == from.lastModified()) return;
        File parent = to.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create " + parent);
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
