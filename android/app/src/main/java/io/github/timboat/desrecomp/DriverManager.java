package io.github.timboat.desrecomp;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Installs an ARM64 Vulkan driver from an AdrenoTools ZIP or a standalone .so into app-private storage. */
final class DriverManager {
    private static final long MAX_ARCHIVE_BYTES = 1024L * 1024L * 1024L;
    private DriverManager() {}

    static File root(Context c) { return new File(c.getFilesDir(), "drivers/custom"); }
    static boolean isRuntimeAvailable(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir, "libadrenotools.so").isFile();
    }
    static boolean isInstalled(Context c) {
        try {
            JSONObject j = new JSONObject(read(new File(root(c), "meta.json")));
            String name = j.optString("libraryName", "");
            File lib = new File(root(c), name);
            return !name.isEmpty() && lib.isFile() && isArm64Elf(lib);
        } catch (Exception e) { return false; }
    }

    /** The picker accepts either a ZIP package or a raw ARM64 Vulkan .so. */
    static File install(Context c, Uri uri) throws IOException {
        String displayName = displayName(c, uri);
        String lower = displayName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".so")) return installLibrary(c, uri, displayName);
        if (!lower.endsWith(".zip") && !lower.endsWith(".adpkg"))
            throw new IOException("Choose an AdrenoTools .zip/.adpkg package or an ARM64 Vulkan .so file");
        return installArchive(c, uri);
    }

    private static File installLibrary(Context c, Uri uri, String displayName) throws IOException {
        if (!isSafeFileName(displayName) || !displayName.toLowerCase(Locale.ROOT).endsWith(".so"))
            throw new IOException("Invalid shared-library filename");
        File tmp = createTemp(c);
        try {
            File lib = new File(tmp, displayName);
            try (InputStream in = c.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(lib)) {
                if (in == null) throw new IOException("Cannot open selected .so file");
                copyLimited(in, out, MAX_ARCHIVE_BYTES);
                out.getFD().sync();
            }
            if (!isArm64Elf(lib)) throw new IOException("Selected .so is not a 64-bit ARM (arm64-v8a) ELF library");
            // AdrenoTools expects meta.json even for a single-library import. Dependencies must be
            // shipped alongside the .so in a ZIP; a standalone .so is suitable only when self-contained.
            JSONObject meta = new JSONObject();
            meta.put("libraryName", displayName);
            meta.put("name", displayName);
            meta.put("version", "Imported .so");
            writeMeta(tmp, meta);
            commit(tmp, root(c));
            return root(c);
        } catch (Exception e) {
            delete(tmp);
            if (e instanceof IOException) throw (IOException)e;
            throw new IOException("Could not import Vulkan library: " + e.getMessage(), e);
        }
    }

    private static File installArchive(Context c, Uri uri) throws IOException {
        File tmp = createTemp(c);
        long total = 0;
        try (InputStream raw = c.getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("Cannot open selected driver archive");
            try (ZipInputStream zip = new ZipInputStream(raw)) {
                byte[] buffer = new byte[128 * 1024];
                for (ZipEntry e; (e = zip.getNextEntry()) != null;) {
                    String name = e.getName().replace('\\', '/');
                    if (name.startsWith("/") || name.equals("..") || name.contains("../") || !isSafeRelativePath(name))
                        throw new IOException("Unsafe path in driver archive: " + name);
                    File out = new File(tmp, name);
                    if (!out.getCanonicalPath().startsWith(tmp.getCanonicalPath() + File.separator))
                        throw new IOException("Unsafe archive entry: " + name);
                    if (e.isDirectory()) {
                        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("Cannot create " + name);
                    } else {
                        File parent = out.getParentFile();
                        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                            throw new IOException("Cannot create driver folder");
                        try (FileOutputStream stream = new FileOutputStream(out)) {
                            for (int n; (n = zip.read(buffer)) != -1;) {
                                total += n;
                                if (total > MAX_ARCHIVE_BYTES) throw new IOException("Driver archive is larger than 1 GiB");
                                stream.write(buffer, 0, n);
                            }
                            stream.getFD().sync();
                        }
                        if (name.endsWith(".so")) out.setExecutable(true, true);
                    }
                    zip.closeEntry();
                }
            }
            File metaFile = findMeta(tmp);
            if (metaFile == null) throw new IOException("AdrenoTools archive does not contain meta.json");
            JSONObject meta = new JSONObject(read(metaFile));
            int schema = meta.optInt("schemaVersion", 1);
            if (schema != 1) throw new IOException("Unsupported driver metadata schemaVersion: " + schema);
            String library = meta.optString("libraryName", "");
            File libraryFile = new File(metaFile.getParentFile(), library);
            if (library.isEmpty() || !isSafeFileName(library) || !libraryFile.isFile())
                throw new IOException("meta.json has no valid libraryName or the library is missing");
            int minApi = meta.optInt("minApi", 0);
            if (minApi > Build.VERSION.SDK_INT)
                throw new IOException("Driver requires Android API " + minApi + "; this device has " + Build.VERSION.SDK_INT);
            if (!isArm64Elf(libraryFile))
                throw new IOException("Driver library is not a 64-bit ARM (arm64-v8a) ELF file");
            // AdrenoTools expects meta.json and libraryName at the selected driver root.
            if (!metaFile.getParentFile().equals(tmp)) {
                File packageRoot = metaFile.getParentFile();
                File[] files = packageRoot.listFiles();
                if (files == null) throw new IOException("Cannot read driver package folder");
                for (File child : files) {
                    File target = new File(tmp, child.getName());
                    if (target.exists()) delete(target);
                    if (!child.renameTo(target)) throw new IOException("Cannot flatten driver package: " + child.getName());
                }
            }
            commit(tmp, root(c));
            return root(c);
        } catch (Exception e) {
            delete(tmp);
            if (e instanceof IOException) throw (IOException)e;
            throw new IOException("Invalid AdrenoTools package: " + e.getMessage(), e);
        }
    }

    private static File createTemp(Context c) throws IOException {
        File base = new File(c.getFilesDir(), "drivers");
        if (!base.isDirectory() && !base.mkdirs()) throw new IOException("Cannot create driver directory");
        File tmp = new File(base, "custom.importing");
        delete(tmp);
        if (!tmp.mkdirs()) throw new IOException("Cannot create temporary driver directory");
        return tmp;
    }
    private static void commit(File tmp, File dest) throws IOException {
        File backup = new File(dest.getParentFile(), "custom.previous");
        delete(backup);
        if (dest.exists() && !dest.renameTo(backup)) throw new IOException("Cannot preserve the current driver");
        if (!tmp.renameTo(dest)) {
            if (backup.exists()) backup.renameTo(dest);
            throw new IOException("Cannot install imported driver");
        }
        delete(backup);
    }
    private static File findMeta(File dir) {
        File direct = new File(dir, "meta.json");
        if (direct.isFile()) return direct;
        File[] children = dir.listFiles();
        if (children != null) for (File child : children) {
            if (child.isDirectory()) {
                File found = findMeta(child);
                if (found != null) return found;
            }
        }
        return null;
    }
    private static boolean isSafeRelativePath(String name) {
        if (name.isEmpty()) return false;
        for (String part : name.split("/")) if (part.equals("..") || part.equals(".")) return false;
        return true;
    }
    private static boolean isSafeFileName(String name) {
        return name != null && !name.isEmpty() && !name.contains("/") && !name.contains("\\")
                && !name.equals(".") && !name.equals("..");
    }
    private static String displayName(Context c, Uri uri) throws IOException {
        try (Cursor cursor = c.getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (col >= 0) return cursor.getString(col);
            }
        } catch (Exception ignored) {}
        String tail = uri.getLastPathSegment();
        if (tail == null || tail.isEmpty()) throw new IOException("Cannot determine selected file name");
        return tail;
    }
    private static void copyLimited(InputStream in, FileOutputStream out, long max) throws IOException {
        byte[] buffer = new byte[128 * 1024];
        long total = 0;
        for (int n; (n = in.read(buffer)) != -1;) {
            total += n;
            if (total > max) throw new IOException("Selected file is larger than 1 GiB");
            out.write(buffer, 0, n);
        }
    }
    private static void writeMeta(File dir, JSONObject meta) throws IOException {
        try (FileOutputStream out = new FileOutputStream(new File(dir, "meta.json"))) {
            out.write(meta.toString(2).getBytes("UTF-8"));
            out.getFD().sync();
        } catch (Exception e) { throw new IOException("Cannot write driver metadata", e); }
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
        int type = (h[16] & 0xff) | ((h[17] & 0xff) << 8);
        int machine = (h[18] & 0xff) | ((h[19] & 0xff) << 8);
        return h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F'
                && h[4] == 2 && h[5] == 1 && type == 3 && machine == 183;
    }
    static String libraryName(Context c) {
        try { return new JSONObject(read(new File(root(c), "meta.json"))).optString("libraryName", ""); }
        catch (Exception e) { return ""; }
    }
    static String describe(Context c) {
        try {
            JSONObject j = new JSONObject(read(new File(root(c), "meta.json")));
            String name = j.optString("name", j.optString("description", "Custom Vulkan driver"));
            String version = j.optString("driverVersion", j.optString("version", ""));
            String lib = j.optString("libraryName", "");
            return name + (version.isEmpty() ? "" : " · " + version) + (lib.isEmpty() ? "" : " · " + lib);
        } catch (Exception e) { return "No custom driver imported"; }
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
