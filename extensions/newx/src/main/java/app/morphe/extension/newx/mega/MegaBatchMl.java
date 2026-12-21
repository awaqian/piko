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
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.shared.Utils;

/**
 * Batch C ML tools (Advanced orders 820-822), gated by the batch toggle
 * {@code newx.advanced.mega_batch_ml_tools} (order 820, default OFF).
 *
 * <p>Face blur and QR/barcode scan reuse the ML Kit models X already
 * bundles: the X 12.53 manifest declares the ML Kit face and barcode
 * registrars and {@code com.google.mlkit.vision.DEPENDENCIES=ocr,face,barcode}
 * (native-manifest report, 2026-12-21). No new dependency is added and
 * nothing is uploaded; detection runs on a user-picked image only.
 * Face detection returns bounding boxes only — it is not face
 * recognition and no identity is derived or stored.
 *
 * <p>Like {@link MegaOcr}, the obfuscated ML Kit API is resolved
 * reflectively by structure: exact public names first
 * ({@code FaceDetection}/{@code BarcodeScanning}), then a structural
 * probe of the known ML Kit packages for a static client factory whose
 * product can {@code process(InputImage) -> Task}. Face vs barcode
 * candidates are told apart by the package of the factory, its options
 * type, or the detector type; ambiguous candidates are refused rather
 * than guessed. If a future X build drops the bundled models, the
 * actions fail with an explicit message instead of silently doing
 * nothing.
 */
public final class MegaBatchMl {
    private MegaBatchMl() {
    }

    static final String BATCH_SETTING_ID = "newx.advanced.mega_batch_ml_tools";

    private static final int PICK_FACE_REQUEST_CODE = 0x5064;
    private static final int PICK_BARCODE_REQUEST_CODE = 0x5065;
    private static final int MAX_IMAGE_EDGE = 3072;
    private static final long ML_TIMEOUT_SECONDS = 60;

    /** Returns true when the batch toggle is on; otherwise tells the user. */
    static boolean requireBatchEnabled() {
        if (MegaFeatures.enabled(BATCH_SETTING_ID, false)) return true;
        Utils.showToastShort("Enable \"Batch ML tools (face blur, QR scan, extras)\" first");
        return false;
    }

    // ------------------------------------------------------------------ actions

    /** Order 821: pick an image, preview detected faces, pixelate, save/share. */
    public static final class FaceBlurAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireBatchEnabled()) return;
            new AlertDialog.Builder(activity)
                    .setTitle("Blur faces in image")
                    .setMessage("Pick an image. Faces are detected on-device with X's "
                            + "bundled ML Kit face model, you preview the boxes, then a "
                            + "pixelated copy can be saved or shared. The original is "
                            + "never modified or uploaded. Detection can miss faces "
                            + "(profile, small, occluded) — check the preview before "
                            + "sharing.")
                    .setPositiveButton("Pick image", (dialog, which) -> pickImage(
                            activity, PICK_FACE_REQUEST_CODE))
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 822: pick an image, decode QR/barcodes on-device, copy the result. */
    public static final class BarcodeScanAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireBatchEnabled()) return;
            new AlertDialog.Builder(activity)
                    .setTitle("Scan QR / barcode from image")
                    .setMessage("Pick an image containing a QR code or barcode. It is "
                            + "decoded on-device with X's bundled ML Kit barcode model. "
                            + "Nothing is opened automatically.")
                    .setPositiveButton("Pick image", (dialog, which) -> pickImage(
                            activity, PICK_BARCODE_REQUEST_CODE))
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    private static void pickImage(Activity activity, int requestCode) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        activity.startActivityForResult(intent, requestCode);
    }

    /** Routed from NewXSettingsActivity.onUnhandledActivityResult. */
    public static boolean handleActivityResult(
            Activity activity, int requestCode, int resultCode, @Nullable Intent data) {
        if (requestCode != PICK_FACE_REQUEST_CODE
                && requestCode != PICK_BARCODE_REQUEST_CODE) {
            return false;
        }
        if (resultCode != Activity.RESULT_OK) return true;
        Uri uri = data == null ? null : data.getData();
        if (uri == null) {
            Utils.showToastShort("No image selected");
            return true;
        }
        if (requestCode == PICK_FACE_REQUEST_CODE) {
            detectFaces(activity, uri);
        } else {
            scanBarcode(activity, uri);
        }
        return true;
    }

    // ------------------------------------------------------------------ face blur

    private static void detectFaces(Activity activity, Uri uri) {
        Utils.showToastShort("Detecting faces…");
        Thread thread = new Thread(() -> {
            Bitmap bitmap = null;
            List<Rect> faces = null;
            String error = null;
            try {
                bitmap = decodeBitmap(activity, uri);
                if (bitmap == null) throw new IllegalStateException("Could not decode image");
                faces = detectFaceBoxes(bitmap);
            } catch (Throwable failure) {
                error = errorText(failure);
                if (bitmap != null) {
                    bitmap.recycle();
                    bitmap = null;
                }
            }
            Bitmap resultBitmap = bitmap;
            List<Rect> resultFaces = faces;
            String resultError = error;
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    if (resultBitmap != null) resultBitmap.recycle();
                    return;
                }
                if (resultError != null) {
                    Utils.showToastShort("Face detection failed: " + resultError);
                } else if (resultFaces == null || resultFaces.isEmpty()) {
                    resultBitmap.recycle();
                    new AlertDialog.Builder(activity)
                            .setTitle("No faces detected")
                            .setMessage("ML Kit found no face in that image. A face can "
                                    + "still be present (profile view, very small, "
                                    + "covered) — do not share it as \"blurred\".")
                            .setPositiveButton("OK", null)
                            .show();
                } else {
                    showFacePreview(activity, resultBitmap, resultFaces);
                }
            });
        }, "piko-batch-face");
        thread.setDaemon(true);
        thread.start();
    }

    private static void showFacePreview(Activity activity, Bitmap bitmap, List<Rect> faces) {
        Bitmap preview = bitmap.copy(Bitmap.Config.ARGB_8888, true);
        if (preview != null) {
            Canvas canvas = new Canvas(preview);
            Paint paint = new Paint();
            paint.setColor(Color.RED);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(4f, bitmap.getWidth() / 200f));
            for (Rect face : faces) canvas.drawRect(expand(face, bitmap), paint);
        }
        ImageView image = new ImageView(activity);
        image.setImageBitmap(preview != null ? preview : bitmap);
        image.setAdjustViewBounds(true);
        new AlertDialog.Builder(activity)
                .setTitle(faces.size() + (faces.size() == 1 ? " face" : " faces")
                        + " detected")
                .setMessage("Red boxes will be pixelated. If any face has no box, "
                        + "cancel — it would stay visible.")
                .setView(image)
                .setPositiveButton("Pixelate", (dialog, which) -> {
                    if (preview != null && preview != bitmap) preview.recycle();
                    Bitmap blurred = pixelateFaces(bitmap, faces);
                    bitmap.recycle();
                    showBlurredResult(activity, blurred);
                })
                .setNegativeButton("Cancel", (dialog, which) -> {
                    if (preview != null && preview != bitmap) preview.recycle();
                    bitmap.recycle();
                })
                .setOnCancelListener(dialog -> {
                    if (preview != null && preview != bitmap) preview.recycle();
                    bitmap.recycle();
                })
                .show();
    }

    /** Expands a face box by 25% per side, clamped to the bitmap. */
    private static Rect expand(Rect face, Bitmap bitmap) {
        int padX = Math.max(8, face.width() / 4);
        int padY = Math.max(8, face.height() / 4);
        return new Rect(
                Math.max(0, face.left - padX),
                Math.max(0, face.top - padY),
                Math.min(bitmap.getWidth(), face.right + padX),
                Math.min(bitmap.getHeight(), face.bottom + padY));
    }

    /**
     * Returns a copy of {@code bitmap} with each expanded face box
     * mosaicked: the region is downscaled to roughly 12 blocks across
     * and drawn back with nearest-neighbour scaling.
     */
    static Bitmap pixelateFaces(Bitmap bitmap, List<Rect> faces) {
        Bitmap out = bitmap.copy(Bitmap.Config.ARGB_8888, true);
        if (out == null) return bitmap;
        Canvas canvas = new Canvas(out);
        Paint paint = new Paint();
        paint.setFilterBitmap(false);
        for (Rect face : faces) {
            Rect region = expand(face, bitmap);
            if (region.width() < 4 || region.height() < 4) continue;
            int blocksX = 12;
            int blocksY = Math.max(4, blocksX * region.height() / Math.max(1, region.width()));
            Bitmap regionBitmap = Bitmap.createBitmap(
                    bitmap, region.left, region.top, region.width(), region.height());
            Bitmap tiny = Bitmap.createScaledBitmap(regionBitmap, blocksX, blocksY, true);
            canvas.drawBitmap(tiny, null, region, paint);
            if (tiny != regionBitmap) tiny.recycle();
            regionBitmap.recycle();
        }
        return out;
    }

    private static void showBlurredResult(Activity activity, Bitmap blurred) {
        ImageView image = new ImageView(activity);
        image.setImageBitmap(blurred);
        image.setAdjustViewBounds(true);
        new AlertDialog.Builder(activity)
                .setTitle("Faces pixelated")
                .setMessage("Check once more that no face is still recognisable, "
                        + "then save or share this copy. EXIF/location from the "
                        + "original is not carried over.")
                .setView(image)
                .setPositiveButton("Save copy", (dialog, which) -> {
                    Uri saved = saveToPictures(activity, blurred);
                    blurred.recycle();
                    Utils.showToastShort(saved != null
                            ? "Saved to Pictures/piko-faceblur"
                            : "Save failed");
                })
                .setNeutralButton("Share copy", (dialog, which) -> {
                    Uri saved = saveToPictures(activity, blurred);
                    blurred.recycle();
                    if (saved == null) {
                        Utils.showToastShort("Save failed, cannot share");
                        return;
                    }
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("image/jpeg");
                    send.putExtra(Intent.EXTRA_STREAM, saved);
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    activity.startActivity(Intent.createChooser(send, "Share blurred image"));
                })
                .setNegativeButton("Discard", (dialog, which) -> blurred.recycle())
                .setOnCancelListener(dialog -> blurred.recycle())
                .show();
    }

    /** Inserts the bitmap into Pictures/piko-faceblur via MediaStore. */
    @Nullable
    private static Uri saveToPictures(Activity activity, Bitmap bitmap) {
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME,
                    "piko-faceblur-" + System.currentTimeMillis() + ".jpg");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        "Pictures/piko-faceblur");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
            }
            Uri uri = activity.getContentResolver().insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return null;
            try (OutputStream out = activity.getContentResolver().openOutputStream(uri)) {
                if (out == null || !bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                    activity.getContentResolver().delete(uri, null, null);
                    return null;
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                activity.getContentResolver().update(uri, done, null, null);
            }
            return uri;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------ barcode

    private static void scanBarcode(Activity activity, Uri uri) {
        Utils.showToastShort("Scanning…");
        Thread thread = new Thread(() -> {
            List<String> values = null;
            String error = null;
            try {
                Bitmap bitmap = decodeBitmap(activity, uri);
                if (bitmap == null) throw new IllegalStateException("Could not decode image");
                try {
                    values = scanBarcodeValues(bitmap);
                } finally {
                    bitmap.recycle();
                }
            } catch (Throwable failure) {
                error = errorText(failure);
            }
            List<String> resultValues = values;
            String resultError = error;
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (resultError != null) {
                    Utils.showToastShort("Scan failed: " + resultError);
                } else if (resultValues == null || resultValues.isEmpty()) {
                    Utils.showToastShort("No QR/barcode found in that image");
                } else {
                    showBarcodeResult(activity, resultValues);
                }
            });
        }, "piko-batch-barcode");
        thread.setDaemon(true);
        thread.start();
    }

    private static void showBarcodeResult(Activity activity, List<String> values) {
        String joined = String.join("\n", values);
        int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
        TextView view = new TextView(activity);
        view.setText(joined);
        view.setTextIsSelectable(true);
        view.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(view);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(values.size() == 1 ? "Barcode result" : "Barcode results")
                .setView(scroll)
                .setPositiveButton("Copy", (dialog, which) -> copyText(activity, joined))
                .setNegativeButton("Close", null);
        String link = singleHttpLink(values);
        if (link != null) {
            builder.setNeutralButton("Open link…", (dialog, which) ->
                    new AlertDialog.Builder(activity)
                            .setTitle("Open this link?")
                            .setMessage(link + "\n\nA scanned code can point anywhere. "
                                    + "Only open it if you trust where the image came from.")
                            .setPositiveButton("Open", (confirm, w) -> {
                                try {
                                    activity.startActivity(new Intent(
                                            Intent.ACTION_VIEW, Uri.parse(link)));
                                } catch (RuntimeException ignored) {
                                    Utils.showToastShort("No app can open that link");
                                }
                            })
                            .setNegativeButton("Cancel", null)
                            .show());
        }
        builder.show();
    }

    @Nullable
    private static String singleHttpLink(List<String> values) {
        String found = null;
        for (String value : values) {
            String trimmed = value.trim();
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                if (found != null && !found.equals(trimmed)) return null;
                found = trimmed;
            }
        }
        return found;
    }

    static void copyText(Activity activity, String text) {
        ClipboardManager clipboard =
                (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("piko batch", text));
            Utils.showToastShort("Copied");
        }
    }

    // ------------------------------------------------------------------ image decode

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
            // Non-JPEG or unreadable EXIF: use the bitmap as decoded.
        }
        if (rotation == 0) return bitmap;
        Matrix matrix = new Matrix();
        matrix.postRotate(rotation);
        Bitmap rotated = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        return rotated;
    }

    private static String errorText(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return message == null ? cause.getClass().getSimpleName() : message;
    }

    // ------------------------------------------------------------------ ML Kit engine

    private enum Kind { FACE, BARCODE }

    private static final class Engine {
        Method inputImageFromBitmap; // static (Bitmap,int) -> InputImage
        Method getClient;            // static () or (options) -> detector
        @Nullable Object options;    // null when the factory takes no argument
        boolean factoryTakesOptions;
        Method process;              // (InputImage) -> Task, on detector hierarchy
        Method awaitTask;            // Tasks.await(Task,long,TimeUnit) or await(Task)
        boolean awaitWithTimeout;
    }

    private static volatile Engine cachedFaceEngine;
    private static volatile Engine cachedBarcodeEngine;

    /** Blocking; call off the UI thread. Returns face bounding boxes. */
    static List<Rect> detectFaceBoxes(Bitmap bitmap) throws Exception {
        Object result = runEngine(Kind.FACE, bitmap);
        List<Rect> boxes = new ArrayList<>();
        for (Object face : asList(result)) {
            Rect box = extractRect(face);
            if (box != null && box.width() > 0 && box.height() > 0) boxes.add(box);
        }
        return boxes;
    }

    /** Blocking; call off the UI thread. Returns raw/display barcode values. */
    static List<String> scanBarcodeValues(Bitmap bitmap) throws Exception {
        Object result = runEngine(Kind.BARCODE, bitmap);
        Set<String> values = new LinkedHashSet<>();
        for (Object barcode : asList(result)) {
            values.addAll(extractStrings(barcode));
        }
        values.removeIf(value -> value.trim().isEmpty());
        return new ArrayList<>(values);
    }

    private static List<?> asList(Object result) {
        return result instanceof List ? (List<?>) result : new ArrayList<>();
    }

    private static Object runEngine(Kind kind, Bitmap bitmap) throws Exception {
        Engine engine = resolveEngine(kind);
        Object inputImage = engine.inputImageFromBitmap.invoke(null, bitmap, 0);
        Object detector = engine.factoryTakesOptions
                ? engine.getClient.invoke(null, engine.options)
                : engine.getClient.invoke(null);
        try {
            Object task = engine.process.invoke(detector, inputImage);
            return engine.awaitWithTimeout
                    ? engine.awaitTask.invoke(null, task, ML_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    : engine.awaitTask.invoke(null, task);
        } finally {
            if (detector instanceof AutoCloseable) {
                try {
                    ((AutoCloseable) detector).close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Rect from a no-arg Rect-returning method, else a Rect field. */
    @Nullable
    private static Rect extractRect(Object target) {
        if (target == null) return null;
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            for (Method method : declaredMethods(type)) {
                if (method.getParameterTypes().length == 0
                        && method.getReturnType() == Rect.class
                        && !Modifier.isStatic(method.getModifiers())) {
                    try {
                        method.setAccessible(true);
                        Object value = method.invoke(target);
                        if (value instanceof Rect) return new Rect((Rect) value);
                    } catch (Throwable ignored) {
                    }
                }
            }
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() != Rect.class || Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if (value instanceof Rect) return new Rect((Rect) value);
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /**
     * String fields of a barcode result. ML Kit's Barcode carries exactly
     * rawValue and displayValue as String fields (typed payloads such as
     * URL/Wi-Fi are nested objects), so distinct non-empty values are the
     * scanned content.
     */
    private static List<String> extractStrings(Object target) {
        List<String> values = new ArrayList<>();
        if (target == null) return values;
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() != String.class || Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if (value instanceof String && !values.contains(value)) {
                        values.add((String) value);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return values;
    }

    private static Engine resolveEngine(Kind kind) throws Exception {
        Engine cached = kind == Kind.FACE ? cachedFaceEngine : cachedBarcodeEngine;
        if (cached != null) return cached;
        synchronized (MegaBatchMl.class) {
            cached = kind == Kind.FACE ? cachedFaceEngine : cachedBarcodeEngine;
            if (cached != null) return cached;
            Engine engine = buildEngine(kind);
            if (kind == Kind.FACE) cachedFaceEngine = engine;
            else cachedBarcodeEngine = engine;
            return engine;
        }
    }

    private static Engine buildEngine(Kind kind) throws Exception {
        ClassLoader loader = MegaBatchMl.class.getClassLoader();
        Engine engine = new Engine();

        // InputImage: static (Bitmap,int) -> own type in vision.common
        // (same structural probe as MegaOcr).
        Class<?> inputImageClass = null;
        Class<?> exactInput = load(loader, "com.google.mlkit.vision.common.InputImage");
        List<Class<?>> inputCandidates = new ArrayList<>();
        if (exactInput != null) inputCandidates.add(exactInput);
        inputCandidates.addAll(probe(loader, "com.google.mlkit.vision.common."));
        for (Class<?> candidate : inputCandidates) {
            Method factory = staticMethod(candidate, candidate, Bitmap.class, int.class);
            if (factory != null) {
                inputImageClass = candidate;
                engine.inputImageFromBitmap = factory;
                break;
            }
        }
        if (inputImageClass == null) {
            throw new IllegalStateException(
                    "ML Kit InputImage not found in this X build; feature unavailable");
        }
        Class<?> taskClass = load(loader, "com.google.android.gms.tasks.Task");
        if (taskClass == null) {
            throw new IllegalStateException("GMS Tasks not found; feature unavailable");
        }

        // Client factory candidates, best score first. Exact public API
        // names win outright; structural candidates must carry the kind
        // in a package name so face and barcode factories that both live
        // in a merged internal class are never confused.
        String kindWord = kind == Kind.FACE ? "face" : "barcode";
        String otherWord = kind == Kind.FACE ? "barcode" : "face";
        List<Class<?>> hosts = new ArrayList<>();
        Class<?> exactHost = load(loader, kind == Kind.FACE
                ? "com.google.mlkit.vision.face.FaceDetection"
                : "com.google.mlkit.vision.barcode.BarcodeScanning");
        if (exactHost != null) hosts.add(exactHost);
        hosts.addAll(probe(loader, "com.google.mlkit.vision." + kindWord + "."));
        hosts.addAll(probe(loader, "com.google.mlkit.vision." + kindWord + ".internal."));
        hosts.addAll(probe(loader,
                "com.google.android.gms.internal.mlkit_vision_" + kindWord + "."));
        hosts.addAll(probe(loader,
                "com.google.android.gms.internal.mlkit_vision_common."));

        Engine best = null;
        int bestScore = -1;
        for (Class<?> host : hosts) {
            for (Method method : declaredMethods(host)) {
                if (!Modifier.isStatic(method.getModifiers())) continue;
                Class<?>[] params = method.getParameterTypes();
                if (params.length > 1) continue;
                Method process = processMethod(
                        method.getReturnType(), inputImageClass, taskClass);
                if (process == null) continue;
                int score = 0;
                if (host == exactHost) score += 100;
                if (host.getName().contains(kindWord)) score += 10;
                if (host.getName().contains(otherWord)) score -= 50;
                if (method.getReturnType().getName().contains(kindWord)) score += 10;
                if (method.getReturnType().getName().contains(otherWord)) score -= 50;
                Object options = null;
                if (params.length == 1) {
                    if (params[0].getName().contains(kindWord)) score += 10;
                    if (params[0].getName().contains(otherWord)) score -= 50;
                    options = buildOptions(params[0]);
                    if (options == null) continue;
                }
                if (score <= 0 || score <= bestScore) continue;
                Engine candidate = new Engine();
                candidate.inputImageFromBitmap = engine.inputImageFromBitmap;
                method.setAccessible(true);
                candidate.getClient = method;
                candidate.options = options;
                candidate.factoryTakesOptions = params.length == 1;
                candidate.process = process;
                best = candidate;
                bestScore = score;
            }
        }
        if (best == null) {
            throw new IllegalStateException("ML Kit " + kindWord
                    + " client not found in this X build; the bundled "
                    + kindWord + " model may have been removed");
        }
        engine = best;

        Class<?> tasks = load(loader, "com.google.android.gms.tasks.Tasks");
        if (tasks != null) {
            engine.awaitTask = staticMethod(
                    tasks, Object.class, taskClass, long.class, TimeUnit.class);
            engine.awaitWithTimeout = engine.awaitTask != null;
            if (engine.awaitTask == null) {
                engine.awaitTask = staticMethod(tasks, Object.class, taskClass);
            }
        }
        if (engine.awaitTask == null) {
            throw new IllegalStateException("GMS Tasks.await not found; feature unavailable");
        }
        return engine;
    }

    /**
     * Builds a default ML Kit options object: a static default instance,
     * a no-arg constructor, or the nested Builder pattern
     * ({@code new Options.Builder().build()}) with obfuscated names.
     */
    @Nullable
    private static Object buildOptions(Class<?> optionsClass) {
        for (Field field : optionsClass.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())
                    || field.getType() != optionsClass) {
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
            return optionsClass.getConstructor().newInstance();
        } catch (Throwable ignored) {
            // Fall through to the Builder pattern.
        }
        for (Class<?> nested : optionsClass.getDeclaredClasses()) {
            Object builder;
            try {
                builder = nested.getConstructor().newInstance();
            } catch (Throwable ignored) {
                continue;
            }
            for (Method method : declaredMethods(nested)) {
                if (method.getParameterTypes().length == 0
                        && method.getReturnType() == optionsClass
                        && !Modifier.isStatic(method.getModifiers())) {
                    try {
                        method.setAccessible(true);
                        Object built = method.invoke(builder);
                        if (built != null) return built;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return null;
    }

    /** (InputImage) -> Task anywhere in the detector hierarchy. */
    @Nullable
    private static Method processMethod(Class<?> detector, Class<?> inputImage, Class<?> task) {
        for (Class<?> type = detector; type != null; type = type.getSuperclass()) {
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

    @Nullable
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

    @Nullable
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
