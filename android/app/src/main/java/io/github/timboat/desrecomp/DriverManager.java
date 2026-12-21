package io.github.timboat.desrecomp;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Imports AdrenoTools driver archives into app-private storage. Never loads code from shared storage. */
final class DriverManager {
    private DriverManager() {}
    static File root(Context c) { return new File(c.getFilesDir(), "drivers/custom"); }
    static boolean isRuntimeAvailable(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir, "libadrenotools.so").isFile();
    }
    static boolean isInstalled(Context c) {
        try {
            JSONObject j = new JSONObject(read(new File(root(c), "meta.json")));
            String name = j.optString("libraryName", "");
            return !name.isEmpty() && new File(root(c), name).isFile();
        } catch (Exception e) { return false; }
    }
    static File install(Context c, Uri uri) throws IOException {
        File base = new File(c.getFilesDir(), "drivers");
        if (!base.isDirectory() && !base.mkdirs()) throw new IOException("Cannot create driver directory");
        File tmp = new File(base, "custom.importing");
        delete(tmp);
        if (!tmp.mkdirs()) throw new IOException("Cannot create temporary driver directory");
        try (InputStream raw = c.getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("Cannot open selected archive");
            try (ZipInputStream zip = new ZipInputStream(raw)) {
                byte[] buffer = new byte[256 * 1024];
                for (ZipEntry e; (e = zip.getNextEntry()) != null;) {
                    String name = e.getName().replace('\\', '/');
                    if (name.startsWith("/") || name.contains("../") || name.equals(".."))
                        throw new IOException("Unsafe path in driver archive");
                    File out = new File(tmp, name);
                    if (!out.getCanonicalPath().startsWith(tmp.getCanonicalPath() + File.separator))
                        throw new IOException("Unsafe archive entry");
                    if (e.isDirectory()) {
                        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("Cannot create " + name);
                    } else {
                        File parent = out.getParentFile();
                        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                            throw new IOException("Cannot create driver folder");
                        try (FileOutputStream stream = new FileOutputStream(out)) {
                            for (int n; (n = zip.read(buffer)) > 0;) stream.write(buffer, 0, n);
                        }
                        if (name.endsWith(".so")) out.setExecutable(true, true);
                    }
                    zip.closeEntry();
                }
            }
        } catch (Exception e) {
            delete(tmp);
            if (e instanceof IOException) throw (IOException)e;
            throw new IOException(e);
        }
        try {
            JSONObject j = new JSONObject(read(new File(tmp, "meta.json")));
            String library = j.optString("libraryName", "");
            if (library.isEmpty() || library.contains("/") || library.contains("..") || !new File(tmp, library).isFile())
                throw new IOException("meta.json has no valid libraryName");
            int minApi = j.optInt("minApi", 0);
            if (minApi > Build.VERSION.SDK_INT)
                throw new IOException("Driver requires Android API " + minApi + "; this device has " + Build.VERSION.SDK_INT);
            if (!isArm64Elf(new File(tmp, library)))
                throw new IOException("Driver library is not a 64-bit ARM (arm64-v8a) ELF file");
        } catch (Exception e) {
            delete(tmp);
            if (e instanceof IOException) throw (IOException)e;
            throw new IOException("Invalid AdrenoTools package: " + e.getMessage());
        }
        File dest = root(c);
        delete(dest);
        if (!tmp.renameTo(dest)) { delete(tmp); throw new IOException("Cannot install imported driver"); }
        return dest;
    }
    private static boolean isArm64Elf(File file) throws IOException {
        byte[] h = new byte[20];
        try (FileInputStream in = new FileInputStream(file)) {
            int at = 0;
            while (at < h.length) {
                int n = in.read(h, at, h.length - at);
                if (n < 0) return false;
                at += n;
            }
        }
        int machine = (h[18] & 0xff) | ((h[19] & 0xff) << 8);
        return h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F'
                && h[4] == 2 && h[5] == 1 && machine == 183;
    }
    static String libraryName(Context c) {
        try { return new JSONObject(read(new File(root(c), "meta.json"))).optString("libraryName", ""); }
        catch (Exception e) { return ""; }
    }
    static void writeRuntimeConfig(Context c) throws IOException {
        File f = new File(c.getFilesDir(), "driver_runtime.conf");
        try (FileOutputStream out = new FileOutputStream(f)) {
            String s = c.getApplicationInfo().nativeLibraryDir + "\n" +
                    (isInstalled(c) ? root(c).getAbsolutePath() : "") + "\n" +
                    (isInstalled(c) ? libraryName(c) : "") + "\n";
            out.write(s.getBytes("UTF-8")); out.getFD().sync();
        }
    }
    private static String read(File f) throws IOException {
        StringBuilder b = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            String line; while ((line = r.readLine()) != null) b.append(line).append('\n');
        }
        return b.toString();
    }
    private static void delete(File f) {
        if (f.isDirectory()) { File[] children = f.listFiles(); if (children != null) for (File x : children) delete(x); }
        if (f.exists()) f.delete();
    }
}
