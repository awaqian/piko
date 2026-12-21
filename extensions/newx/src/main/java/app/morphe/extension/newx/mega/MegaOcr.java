/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.shared.Utils;

/**
 * AB OCR (Advanced order 751), gated by the AB toggle (order 718).
 *
 * <p>There is no OCR code in the extension and no new dependency is added:
 * X itself bundles ML Kit text recognition. Proven on X 12.53.0-prod.01
 * (base APK + arm64 split): {@code assets/mlkit-google-ocr-models/} Latin
 * models, {@code libmlkit_google_ocr_pipeline.so}, and the ML Kit classes
 * {@code com.google.mlkit.vision.text.*}. Their public API is obfuscated
 * (12.53: InputImage = {@code vision.common.a} with static
 * {@code a(Bitmap,int)}, Latin options = {@code vision.text.latin.a} with a
 * static default instance, {@code TextRecognition.getClient(options)} merged
 * into {@code gms.internal.mlkit_vision_common.k6.c(...)}, recognizer
 * {@code vision.text.internal.c} whose inherited {@code b(InputImage)}
 * returns a {@code com.google.android.gms.tasks.Task}, result
 * {@code vision.text.e} with the recognized text in a String field).
 *
 * <p>Because those names reshuffle between X releases, the engine is
 * resolved reflectively by structure, not by trusting one name: exact 12.53
 * names are tried first, then the known ML Kit packages are probed for
 * classes/methods with the signatures above. Recognition runs fully
 * on-device with X's bundled Latin-script model; other scripts are not
 * bundled and will not be recognized.
 */
public final class MegaOcr {
    private MegaOcr() {
    }

    private static final int PICK_IMAGE_REQUEST_CODE = 0x5063;
    private static final int MAX_IMAGE_EDGE = 2048;
    private static final long OCR_TIMEOUT_SECONDS = 60;

    // ------------------------------------------------------------------ action

    /** Order 751 (AB): OCR an image picked from storage or the clipboard. */
    public static final class OcrImageAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !MegaCosmeticsActions.requireAbEnabled()) return;
            new AlertDialog.Builder(activity)
                    .setTitle("OCR image (AB)")
                    .setMessage("Extract text on-device with X's bundled ML Kit Latin "
                            + "model. Nothing is uploaded.")
                    .setPositiveButton("Pick image", (dialog, which) -> {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("image/*");
                        activity.startActivityForResult(intent, PICK_IMAGE_REQUEST_CODE);
                    })
                    .setNeutralButton("Clipboard image", (dialog, which) -> {
                        Uri uri = clipboardImageUri(activity);
                        if (uri == null) {
                            Utils.showToastShort("No image in the clipboard");
                            return;
                        }
                        recognizeUri(activity, uri);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    private static Uri clipboardImageUri(Activity activity) {
        try {
            ClipboardManager clipboard =
                    (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null || !clipboard.hasPrimaryClip()) return null;
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return null;
            return clip.getItemAt(0).getUri();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** Routed from NewXSettingsActivity.onUnhandledActivityResult. */
    public static boolean handleActivityResult(
            Activity activity, int requestCode, int resultCode, @Nullable Intent data) {
        if (requestCode != PICK_IMAGE_REQUEST_CODE) return false;
        if (resultCode != Activity.RESULT_OK) return true;
        Uri uri = data == null ? null : data.getData();
        if (uri == null) {
            Utils.showToastShort("No image selected");
            return true;
        }
        recognizeUri(activity, uri);
        return true;
    }

    private static void recognizeUri(Activity activity, Uri uri) {
        Utils.showToastShort("Running OCR…");
        Thread thread = new Thread(() -> {
            String text;
            String error = null;
            try {
                Bitmap bitmap = decodeBitmap(activity, uri);
                if (bitmap == null) throw new IllegalStateException("Could not decode image");
                try {
                    text = recognizeText(bitmap);
                } finally {
                    bitmap.recycle();
                }
            } catch (Throwable failure) {
                text = null;
                error = failure.getMessage() == null
                        ? failure.getClass().getSimpleName() : failure.getMessage();
            }
            String resultText = text;
            String resultError = error;
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (resultError != null) {
                    Utils.showToastShort("OCR failed: " + resultError);
                } else if (resultText == null || resultText.trim().isEmpty()) {
                    Utils.showToastShort("OCR found no text in that image");
                } else {
                    showResult(activity, resultText.trim());
                }
            });
        }, "piko-mega-ocr");
        thread.setDaemon(true);
        thread.start();
    }

    private static void showResult(Activity activity, String text) {
        int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextIsSelectable(true);
        view.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(view);
        new AlertDialog.Builder(activity)
                .setTitle("OCR result")
                .setView(scroll)
                .setPositiveButton("Copy", (dialog, which) -> {
                    ClipboardManager clipboard = (ClipboardManager)
                            activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("piko OCR", text));
                        Utils.showToastShort("OCR text copied");
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** Decodes downsampled to {@link #MAX_IMAGE_EDGE} and applies EXIF rotation. */
    private static Bitmap decodeBitmap(Activity activity, Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
            if (input == null) return null;
            BitmapFactory.decodeStream(input, null, bounds);
        }
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_IMAGE_EDGE) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap bitmap;
        try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
            if (input == null) return null;
            bitmap = BitmapFactory.decodeStream(input, null, options);
        }
        if (bitmap == null) return null;
        int rotation = 0;
        try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
            if (input != null) {
                int orientation = new ExifInterface(input).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (orientation == ExifInterface.ORIENTATION_ROTATE_90) rotation = 90;
                else if (orientation == ExifInterface.ORIENTATION_ROTATE_180) rotation = 180;
                else if (orientation == ExifInterface.ORIENTATION_ROTATE_270) rotation = 270;
            }
        } catch (Throwable ignored) {
            // Non-JPEG or unreadable EXIF: OCR the bitmap as decoded.
        }
        if (rotation == 0) return bitmap;
        Matrix matrix = new Matrix();
        matrix.postRotate(rotation);
        Bitmap rotated = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        return rotated;
    }

    // ------------------------------------------------------------------ engine

    private static final class Engine {
        Method inputImageFromBitmap; // static (Bitmap,int) -> InputImage
        Object options;              // Latin TextRecognizerOptions instance
        Method getClient;            // static (options) -> recognizer
        Method process;              // (InputImage) -> Task, on recognizer hierarchy
        Method awaitTask;            // Tasks.await(Task,long,TimeUnit) or await(Task)
        boolean awaitWithTimeout;
    }

    private static volatile Engine cachedEngine;

    /**
     * Runs X's bundled ML Kit Latin text recognizer on {@code bitmap} and
     * returns the recognized text (possibly empty). Blocking; call off the
     * UI thread.
     */
    static String recognizeText(Bitmap bitmap) throws Exception {
        Engine engine = resolveEngine();
        Object inputImage = engine.inputImageFromBitmap.invoke(null, bitmap, 0);
        Object recognizer = engine.getClient.invoke(null, engine.options);
        try {
            Object task = engine.process.invoke(recognizer, inputImage);
            Object result = engine.awaitWithTimeout
                    ? engine.awaitTask.invoke(null, task, OCR_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    : engine.awaitTask.invoke(null, task);
            return extractText(result);
        } finally {
            if (recognizer instanceof AutoCloseable) {
                try {
                    ((AutoCloseable) recognizer).close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Longest String field of the ML Kit Text result; block-join fallback. */
    private static String extractText(Object result) {
        if (result == null) return "";
        String best = longestStringField(result);
        if (best != null && !best.trim().isEmpty()) return best;
        StringBuilder joined = new StringBuilder();
        collectBlockText(result, joined, 0);
        return joined.toString().trim();
    }

    private static String longestStringField(Object target) {
        String best = null;
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() != String.class || Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    String value = (String) field.get(target);
                    if (value != null && (best == null || value.length() > best.length())) {
                        best = value;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return best;
    }

    private static void collectBlockText(Object target, StringBuilder out, int depth) {
        if (target == null || depth > 4) return;
        if (target instanceof Iterable) {
            for (Object item : (Iterable<?>) target) collectBlockText(item, out, depth + 1);
            return;
        }
        String text = longestStringField(target);
        if (text != null && !text.trim().isEmpty()) {
            if (out.length() > 0) out.append('\n');
            out.append(text.trim());
            return;
        }
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())
                        || !Iterable.class.isAssignableFrom(field.getType())) continue;
                try {
                    field.setAccessible(true);
                    collectBlockText(field.get(target), out, depth + 1);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static Engine resolveEngine() throws Exception {
        Engine cached = cachedEngine;
        if (cached != null) return cached;
        synchronized (MegaOcr.class) {
            if (cachedEngine != null) return cachedEngine;
            ClassLoader loader = MegaOcr.class.getClassLoader();
            Engine engine = new Engine();

            // InputImage: static (Bitmap,int) -> own type in vision.common.
            Class<?> inputImageClass = null;
            for (Class<?> candidate : probe(loader, "com.google.mlkit.vision.common.")) {
                Method factory = staticMethod(candidate, candidate, Bitmap.class, int.class);
                if (factory != null) {
                    inputImageClass = candidate;
                    engine.inputImageFromBitmap = factory;
                    break;
                }
            }
            if (inputImageClass == null) {
                throw new IllegalStateException(
                        "ML Kit InputImage not found in this X build; OCR unavailable");
            }

            // Latin options: public no-arg ctor + static default instance.
            Class<?> optionsClass = null;
            for (Class<?> candidate : probe(loader, "com.google.mlkit.vision.text.latin.")) {
                Object instance = defaultInstance(candidate);
                if (instance != null) {
                    optionsClass = candidate;
                    engine.options = instance;
                    break;
                }
            }
            if (optionsClass == null) {
                throw new IllegalStateException(
                        "ML Kit Latin text options not found in this X build; OCR unavailable");
            }

            // TextRecognition.getClient(options): merged into a gms.internal
            // class; find a static (options) -> recognizer whose type can
            // process(InputImage) -> Task. Exact 12.53 name first.
            List<Class<?>> hosts = new ArrayList<>();
            Class<?> exact = load(loader,
                    "com.google.android.gms.internal.mlkit_vision_common.k6");
            if (exact != null) hosts.add(exact);
            hosts.addAll(probe(loader,
                    "com.google.android.gms.internal.mlkit_vision_common."));
            Class<?> taskClass = load(loader, "com.google.android.gms.tasks.Task");
            for (Class<?> host : hosts) {
                for (Method method : declaredMethods(host)) {
                    if (!Modifier.isStatic(method.getModifiers())
                            || method.getParameterTypes().length != 1
                            || method.getParameterTypes()[0] != optionsClass) {
                        continue;
                    }
                    Method process = processMethod(
                            method.getReturnType(), inputImageClass, taskClass);
                    if (process == null) continue;
                    method.setAccessible(true);
                    engine.getClient = method;
                    engine.process = process;
                    break;
                }
                if (engine.getClient != null) break;
            }
            if (engine.getClient == null) {
                throw new IllegalStateException(
                        "ML Kit TextRecognition.getClient not found in this X build; "
                                + "OCR unavailable");
            }

            // Tasks.await with timeout preferred.
            Class<?> tasks = load(loader, "com.google.android.gms.tasks.Tasks");
            if (tasks != null && taskClass != null) {
                engine.awaitTask = staticMethod(
                        tasks, Object.class, taskClass, long.class, TimeUnit.class);
                engine.awaitWithTimeout = engine.awaitTask != null;
                if (engine.awaitTask == null) {
                    engine.awaitTask = staticMethod(tasks, Object.class, taskClass);
                }
            }
            if (engine.awaitTask == null) {
                throw new IllegalStateException("GMS Tasks.await not found; OCR unavailable");
            }
            cachedEngine = engine;
            return engine;
        }
    }

    /** (InputImage) -> Task anywhere in the recognizer hierarchy. */
    private static Method processMethod(Class<?> recognizer, Class<?> inputImage, Class<?> task) {
        if (task == null) return null;
        for (Class<?> type = recognizer; type != null; type = type.getSuperclass()) {
            for (Method method : declaredMethods(type)) {
                if (method.getParameterTypes().length == 1
                        && method.getParameterTypes()[0] == inputImage
                        && task.isAssignableFrom(method.getReturnType())) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }

    private static Object defaultInstance(Class<?> candidate) {
        try {
            candidate.getConstructor();
        } catch (Throwable ignored) {
            return null;
        }
        for (Field field : candidate.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() != candidate) {
                continue;
            }
            try {
                field.setAccessible(true);
                Object value = field.get(null);
                if (value != null) return value;
            } catch (Throwable ignored) {
            }
        }
        try {
            return candidate.getConstructor().newInstance();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method staticMethod(
            Class<?> host, Class<?> returnType, Class<?>... parameters) {
        for (Method method : declaredMethods(host)) {
            if (!Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != returnType
                    || method.getParameterTypes().length != parameters.length) {
                continue;
            }
            boolean matches = true;
            for (int i = 0; i < parameters.length; i++) {
                if (method.getParameterTypes()[i] != parameters[i]) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }

    private static Method[] declaredMethods(Class<?> type) {
        try {
            return type.getDeclaredMethods();
        } catch (Throwable ignored) {
            return new Method[0];
        }
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Obfuscated single/double-letter class names in an ML Kit package
     * (a..z, aa..zz), loaded without static initialization.
     */
    private static List<Class<?>> probe(ClassLoader loader, String packagePrefix) {
        List<Class<?>> found = new ArrayList<>();
        for (char first = 'a'; first <= 'z'; first++) {
            Class<?> single = load(loader, packagePrefix + first);
            if (single != null) found.add(single);
            for (char second = 'a'; second <= 'z'; second++) {
                Class<?> pair = load(loader, packagePrefix + first + second);
                if (pair != null) found.add(pair);
            }
        }
        return found;
    }
}
