package io.github.timboat.desrecomp;

import android.os.Bundle;
import android.view.Display;
import android.view.ViewGroup;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import org.libsdl.app.SDL;
import org.libsdl.app.SDLActivity;

/** SDL activity with persistent launch diagnostics and on-screen controls. */
public class DeSActivity extends SDLActivity {
    static volatile boolean sStarted;
    private static final String DIAG_TAG = "DeSLaunch";
    private static final Object DIAG_LOCK = new Object();
    private static volatile boolean sCrashHandlerInstalled;
    private String mOwnMain;

    private static void trace(android.content.Context context, String message, Throwable error) {
        StringBuilder line = new StringBuilder();
        line.append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()))
                .append(" ").append(message);
        if (error != null) {
            StringWriter sw = new StringWriter();
            error.printStackTrace(new PrintWriter(sw));
            line.append("\n").append(sw);
        }
        android.util.Log.e(DIAG_TAG, line.toString());
        synchronized (DIAG_LOCK) {
            File dir = context.getExternalFilesDir("logs");
            if (dir == null) dir = new File(context.getFilesDir(), "logs");
            if (!dir.isDirectory()) dir.mkdirs();
            File file = new File(dir, "launch_diagnostics.txt");
            try (FileWriter writer = new FileWriter(file, true)) {
                writer.write(line.toString());
                writer.write("\n");
                writer.flush();
            } catch (Exception writeError) {
                android.util.Log.e(DIAG_TAG, "Cannot write launch diagnostics to " + file, writeError);
            }
        }
    }

    private void installCrashHandler() {
        if (sCrashHandlerInstalled) return;
        synchronized (DIAG_LOCK) {
            if (sCrashHandlerInstalled) return;
            final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                trace(this, "UNCAUGHT JAVA EXCEPTION on thread " + thread.getName(), error);
                if (previous != null) previous.uncaughtException(thread, error);
            });
            sCrashHandlerInstalled = true;
        }
    }

    @Override
    protected String[] getLibraries() {
        return new String[] { "SDL2", "main" };
    }

    @Override
    public void loadLibraries() {
        trace(this, "loadLibraries: begin", null);
        try {
            DriverManager.writeRuntimeConfig(this);
            trace(this, "driver runtime config written; customInstalled=" + DriverManager.isInstalled(this)
                    + "; driver=" + DriverManager.describe(this), null);
        } catch (Throwable e) {
            trace(this, "driver runtime config FAILED", e);
            if (e instanceof RuntimeException) throw (RuntimeException)e;
            throw new RuntimeException(e);
        }

        try {
            trace(this, "loading SDL2", null);
            SDL.loadLibrary("SDL2", this);
            trace(this, "SDL2 loaded", null);

            boolean custom = "custom".equals(LauncherActivity.readIni(
                    new File(getExternalFilesDir(null), "launcher.ini")).get("DES_GPU_DRIVER"));
            if (custom && DriverManager.isInstalled(this)) {
                trace(this, "loading libadrenotools.so", null);
                System.loadLibrary("adrenotools");
                trace(this, "libadrenotools.so loaded", null);
            } else {
                trace(this, "AdrenoTools load skipped; selection=" + (custom ? "custom package unavailable" : "system"), null);
            }

            if (GameLibrary.isBundled(this)) {
                trace(this, "loading bundled libmain.so", null);
                System.loadLibrary("main");
                trace(this, "bundled libmain.so loaded", null);
                return;
            }
            trace(this, "installing private game library", null);
            File dir = GameLibrary.install(this);
            trace(this, "game library directory=" + dir.getAbsolutePath(), null);
            File cxx = new File(dir, GameLibrary.CXX);
            if (cxx.isFile()) {
                trace(this, "loading " + cxx.getName(), null);
                System.load(cxx.getPath());
                trace(this, cxx.getName() + " loaded", null);
            }
            mOwnMain = new File(dir, GameLibrary.MAIN).getPath();
            trace(this, "loading private libmain.so: " + mOwnMain, null);
            System.load(mOwnMain);
            trace(this, "private libmain.so loaded", null);
        } catch (Throwable e) {
            trace(this, "NATIVE LIBRARY LOAD FAILED", e);
            if (e instanceof Error) throw (Error)e;
            if (e instanceof RuntimeException) throw (RuntimeException)e;
            throw new RuntimeException(e);
        }
    }

    @Override
    protected String getMainSharedObject() {
        return mOwnMain != null ? mOwnMain : super.getMainSharedObject();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        sStarted = true;
        installCrashHandler();
        trace(this, "DeSActivity.onCreate: before SDL super.onCreate", null);
        super.onCreate(savedInstanceState);
        trace(this, "DeSActivity.onCreate: SDL super.onCreate returned; brokenLibraries=" + mBrokenLibraries
                + "; layout=" + (mLayout != null), null);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (mLayout != null && !mBrokenLibraries) {
            mLayout.addView(new TouchControls(this),
                    new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            if (isFpsHudEnabled()) mLayout.addView(new FpsHud(this),
                    new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        applyDisplayRate();
        trace(this, "DeSActivity.onCreate: complete", null);
    }

    private boolean isFpsHudEnabled() {
        boolean enabled = true;
        File dir = getExternalFilesDir(null);
        for (String name : new String[] { "launcher.ini", "des.ini" }) {
            File ini = dir == null ? null : new File(dir, name);
            if (ini == null || !ini.isFile()) continue;
            try (BufferedReader r = new BufferedReader(new FileReader(ini))) {
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.startsWith("DES_FPS_HUD=")) enabled = !"0".equals(line.substring(12).trim());
                }
            } catch (Exception e) { trace(this, "Could not read " + name + " for FPS HUD", e); }
        }
        return enabled;
    }

    private void applyDisplayRate() {
        float want = 120f;
        try {
            File dir = getExternalFilesDir(null);
            for (String name : new String[] { "launcher.ini", "des.ini" }) {
                File ini = dir == null ? null : new File(dir, name);
                if (ini == null || !ini.isFile()) continue;
                try (BufferedReader r = new BufferedReader(new FileReader(ini))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        line = line.trim();
                        if (line.startsWith("DES_DISPLAY_HZ=")) want = Float.parseFloat(line.substring(15).trim());
                    }
                }
            }
        } catch (Exception e) {
            trace(this, "Could not read display-rate setting", e);
            return;
        }
        if (want <= 0f) return;
        Display d = getWindowManager().getDefaultDisplay();
        Display.Mode cur = d.getMode(), best = null;
        for (Display.Mode m : d.getSupportedModes()) {
            if (m.getPhysicalWidth() != cur.getPhysicalWidth() || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
            if (Math.abs(m.getRefreshRate() - want) < 1.0f) best = m;
        }
        if (best == null) return;
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.preferredDisplayModeId = best.getModeId();
        getWindow().setAttributes(lp);
    }
}
