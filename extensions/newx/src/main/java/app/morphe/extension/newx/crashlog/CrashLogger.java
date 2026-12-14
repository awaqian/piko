package app.morphe.extension.newx.crashlog;

import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Writes uncaught-exception stack traces to Download/x-piko-logs/ so crashes
 * can be inspected without Termux/logcat. Uses the MediaStore Downloads
 * collection (no permission needed under scoped storage) and falls back to
 * the app-specific external files dir. Never throws.
 */
public final class CrashLogger {
    private CrashLogger() { }

    private static volatile boolean installed;
    private static Context appContext;

    public static void install(Context context) {
        try {
            if (installed || context == null) return;
            installed = true;
            appContext = context.getApplicationContext();
            final Thread.UncaughtExceptionHandler previous =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                try {
                    writeCrashLog(thread, throwable);
                } catch (Throwable ignored) {
                    // The logger must never crash the app itself.
                }
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void writeCrashLog(Thread thread, Throwable throwable) throws Exception {
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String fileName = "crash-" + stamp + ".txt";

        StringWriter buffer = new StringWriter();
        PrintWriter writer = new PrintWriter(buffer);
        writer.println("X piko crash log");
        writer.println("Time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date()));
        writer.println("Thread: " + (thread != null ? thread.getName() : "?"));
        writer.println("Device: " + Build.MANUFACTURER + " " + Build.MODEL
                + " (Android " + Build.VERSION.RELEASE + ", API " + Build.VERSION.SDK_INT + ")");
        try {
            PackageInfo info = appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0);
            writer.println("App: " + appContext.getPackageName()
                    + " " + info.versionName + " (" + info.getLongVersionCode() + ")");
        } catch (Throwable ignored) {
        }
        writer.println();
        if (throwable != null) {
            throwable.printStackTrace(writer);
        }
        writer.flush();
        byte[] bytes = buffer.toString().getBytes(StandardCharsets.UTF_8);

        if (writeViaMediaStore(fileName, bytes)) return;
        writeToExternalFilesDir(fileName, bytes);
    }

    private static boolean writeViaMediaStore(String fileName, byte[] bytes) {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/x-piko-logs");
            Uri uri = appContext.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return false;
            try (OutputStream out = appContext.getContentResolver().openOutputStream(uri)) {
                if (out == null) return false;
                out.write(bytes);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void writeToExternalFilesDir(String fileName, byte[] bytes) throws Exception {
        File base = appContext.getExternalFilesDir(null);
        if (base == null) base = appContext.getFilesDir();
        File dir = new File(base, "x-piko-logs");
        if (!dir.exists()) dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(dir, fileName))) {
            out.write(bytes);
        }
    }
}
