/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.Rect;
import android.media.ExifInterface;
import android.media.FaceDetector;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.newx.translation.TranslationProvider;
import app.morphe.extension.newx.translation.TranslationResult;
import app.morphe.extension.newx.translation.TranslatorConfig;
import app.morphe.extension.shared.Utils;

/**
 * Batch E media actions: OCR + translate (882) and batch face blur +
 * EXIF strip (884). OCR reuses MegaOcr's on-device ML Kit engine.
 * Translation has no bundled offline model in X (the ML Kit dependency
 * list is ocr/face/barcode only), so it goes through the existing piko
 * translator provider and is labelled online in the UI. Face detection
 * uses the framework FaceDetector (frontal faces); results are counted
 * and confirmed before anything is saved, and the user is told to check
 * the output before sharing.
 */
public final class MegaExtraMediaActions {
    private MegaExtraMediaActions() { }

    static final int PICK_OCR_IMAGE_REQUEST_CODE = 0x5070;
    static final int PICK_OCR_VIDEO_REQUEST_CODE = 0x5071;
    static final int PICK_FACE_IMAGES_REQUEST_CODE = 0x5072;
    private static final int MAX_FACE_BATCH = 20;
    private static final int MAX_FACES_PER_IMAGE = 16;
    private static volatile long pendingVideoFrameSecond = -1L;

    // ================= 882: OCR + translate =================

    public static final class OcrTranslateAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !MegaExtraActions.requireEnabled(
                    MegaExtra.SETTING_OCR_TRANSLATE, "OCR + translate hasil OCR")) {
                return;
            }
            String[] items = {
                    "OCR gambar lalu translate",
                    "OCR frame video (tengah) lalu translate",
                    "OCR frame video (detik tertentu) lalu translate",
            };
            new AlertDialog.Builder(activity)
                    .setTitle("OCR + translate")
                    .setMessage("OCR di perangkat. Translate online lewat provider "
                            + "translator piko (tidak ada model translate offline di X).")
                    .setItems(items, (dialog, which) -> {
                        if (which == 0) {
                            pick(activity, "image/*", PICK_OCR_IMAGE_REQUEST_CODE, false);
                        } else if (which == 1) {
                            pendingVideoFrameSecond = -1L;
                            pick(activity, "video/*", PICK_OCR_VIDEO_REQUEST_CODE, false);
                        } else {
                            askVideoSecond(activity);
                        }
                    })
                    .setNegativeButton("Batal", null)
                    .show();
        }
    }

    private static void askVideoSecond(Activity activity) {
        LinearLayout box = MegaExtraActions.column(activity);
        EditText second = MegaExtraActions.field(activity, "Detik ke- (mis. 5)", "0", 1);
        second.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        box.addView(second);
        new AlertDialog.Builder(activity)
                .setTitle("Frame video")
                .setView(box)
                .setPositiveButton("Pilih video", (dialog, which) -> {
                    try {
                        pendingVideoFrameSecond =
                                Long.parseLong(MegaExtraActions.textOf(second).trim());
                    } catch (NumberFormatException ignored) {
                        pendingVideoFrameSecond = 0L;
                    }
                    pick(activity, "video/*", PICK_OCR_VIDEO_REQUEST_CODE, false);
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private static void pick(Activity activity, String type, int requestCode, boolean multiple) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(type);
        if (multiple) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        activity.startActivityForResult(intent, requestCode);
    }

    private static void ocrAndTranslate(Activity activity, Bitmap bitmap) {
        Utils.showToastShort("Menjalankan OCR…");
        Thread thread = new Thread(() -> {
            String ocrText = null;
            String translated = null;
            String providerName = null;
            String error = null;
            try {
                ocrText = MegaOcr.recognizeText(bitmap);
                if (ocrText != null && !ocrText.trim().isEmpty()) {
                    TranslationProvider provider = textProvider();
                    if (provider == null) {
                        error = "Tidak ada provider translator teks yang aktif";
                    } else {
                        providerName = provider.displayName();
                        TranslationResult result = provider.translateText(
                                ocrText.trim(), null,
                                TranslatorConfig.shared().resolvedTargetLanguage());
                        translated = result == null ? null : result.text;
                    }
                }
            } catch (Throwable failure) {
                error = failure.getMessage() == null
                        ? failure.getClass().getSimpleName() : failure.getMessage();
            } finally {
                bitmap.recycle();
            }
            String finalOcr = ocrText;
            String finalTranslated = translated;
            String finalProvider = providerName;
            String finalError = error;
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (finalOcr == null || finalOcr.trim().isEmpty()) {
                    Utils.showToastShort(finalError != null
                            ? "OCR gagal: " + finalError
                            : "OCR tidak menemukan teks");
                    return;
                }
                showOcrResult(activity, finalOcr.trim(), finalTranslated,
                        finalProvider, finalError);
            });
        }, "piko-mega-extra-ocr-translate");
        thread.setDaemon(true);
        thread.start();
    }

    private static TranslationProvider textProvider() {
        try {
            TranslatorConfig config = TranslatorConfig.shared();
            TranslationProvider selected = config.selected();
            if (selected != null && selected.supportsText()) return selected;
            for (TranslationProvider provider : config.providers()) {
                if (provider != null && provider.supportsText()) return provider;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static void showOcrResult(
            Activity activity, String ocrText, String translated,
            String providerName, String error) {
        StringBuilder body = new StringBuilder();
        body.append("— OCR —\n").append(ocrText);
        if (translated != null && !translated.trim().isEmpty()) {
            body.append("\n\n— Translate (").append(providerName)
                    .append(", online) —\n").append(translated.trim());
        } else if (error != null) {
            body.append("\n\nTranslate gagal: ").append(error);
        }
        int pad = MegaExtraActions.pad(activity);
        TextView view = new TextView(activity);
        view.setText(body.toString());
        view.setTextIsSelectable(true);
        view.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(view);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("OCR + translate")
                .setView(scroll)
                .setPositiveButton("Salin OCR", (dialog, which) -> {
                    MegaExtra.copyToClipboard(activity, ocrText);
                    Utils.showToastShort("Teks OCR disalin");
                })
                .setNegativeButton("Tutup", null);
        if (translated != null && !translated.trim().isEmpty()) {
            builder.setNeutralButton("Salin translate", (dialog, which) -> {
                MegaExtra.copyToClipboard(activity, translated.trim());
                Utils.showToastShort("Hasil translate disalin");
            });
        }
        builder.show();
    }

    private static Bitmap videoFrame(Activity activity, Uri uri, long second) throws Exception {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(activity, uri);
            long atUs;
            if (second >= 0L) {
                atUs = second * 1_000_000L;
            } else {
                String duration = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION);
                long durationMs = duration == null ? 0L : Long.parseLong(duration);
                atUs = durationMs * 500L; // middle frame
            }
            Bitmap frame = retriever.getFrameAtTime(
                    atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) throw new IllegalStateException("Frame video tidak terbaca");
            return frame;
        } finally {
            try {
                retriever.release();
            } catch (Throwable ignored) { }
        }
    }

    // ================= 884: batch face blur + EXIF strip =================

    public static final class FaceBlurExifAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !MegaExtraActions.requireEnabled(
                    MegaExtra.SETTING_FACE_EXIF, "Blur wajah batch + strip EXIF")) {
                return;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("Blur wajah batch + strip EXIF")
                    .setMessage("Pilih sampai " + MAX_FACE_BATCH + " gambar. Semua wajah "
                            + "menghadap kamera diburamkan, metadata EXIF dibuang, hasil "
                            + "disimpan ke Download/piko-clean. Deteksi bisa melewatkan "
                            + "wajah miring/kecil — periksa hasil sebelum share/upload.")
                    .setPositiveButton("Pilih gambar", (dialog, which) ->
                            pick(activity, "image/*", PICK_FACE_IMAGES_REQUEST_CODE, true))
                    .setNegativeButton("Batal", null)
                    .show();
        }
    }

    private static final class FacePlan {
        final Uri uri;
        final String name;
        final int faces;

        FacePlan(Uri uri, String name, int faces) {
            this.uri = uri;
            this.name = name;
            this.faces = faces;
        }
    }

    private static void planFaceBatch(Activity activity, List<Uri> uris) {
        Utils.showToastShort("Mendeteksi wajah di " + uris.size() + " gambar…");
        Thread thread = new Thread(() -> {
            List<FacePlan> plans = new ArrayList<>();
            for (Uri uri : uris) {
                int faces = 0;
                Bitmap bitmap = null;
                try {
                    bitmap = decodeForFace(activity, uri, 1600);
                    if (bitmap != null) faces = detectFaces(bitmap).size();
                } catch (Throwable ignored) { }
                if (bitmap != null) bitmap.recycle();
                plans.add(new FacePlan(uri, displayName(activity, uri), faces));
            }
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                StringBuilder body = new StringBuilder();
                int totalFaces = 0;
                for (FacePlan plan : plans) {
                    totalFaces += plan.faces;
                    body.append("- ").append(plan.name).append(": ")
                            .append(plan.faces).append(" wajah\n");
                }
                body.append("\nTotal ").append(totalFaces)
                        .append(" wajah akan diburamkan. EXIF semua file dibuang.")
                        .append("\nGambar tanpa wajah tetap dibersihkan EXIF-nya.");
                new AlertDialog.Builder(activity)
                        .setTitle("Konfirmasi proses batch")
                        .setMessage(body.toString().trim())
                        .setPositiveButton("Proses + simpan", (dialog, which) ->
                                processFaceBatch(activity, plans))
                        .setNegativeButton("Batal", null)
                        .show();
            });
        }, "piko-mega-extra-face-plan");
        thread.setDaemon(true);
        thread.start();
    }

    private static void processFaceBatch(Activity activity, List<FacePlan> plans) {
        Utils.showToastShort("Memproses " + plans.size() + " gambar…");
        Thread thread = new Thread(() -> {
            List<Uri> saved = new ArrayList<>();
            List<String> report = new ArrayList<>();
            for (FacePlan plan : plans) {
                try {
                    Uri out = processOneFaceImage(activity, plan);
                    if (out != null) {
                        saved.add(out);
                        report.add("- " + plan.name + ": " + plan.faces
                                + " wajah diburamkan, EXIF dibuang");
                    } else {
                        report.add("- " + plan.name + ": GAGAL disimpan");
                    }
                } catch (Throwable failure) {
                    report.add("- " + plan.name + ": GAGAL ("
                            + failure.getClass().getSimpleName() + ")");
                }
            }
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                StringBuilder body = new StringBuilder();
                for (String line : report) body.append(line).append('\n');
                body.append("\nTersimpan di Download/piko-clean. "
                        + "Periksa hasil sebelum share/upload.");
                AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                        .setTitle("Selesai (" + saved.size() + "/" + plans.size() + ")")
                        .setMessage(body.toString().trim())
                        .setPositiveButton("OK", null);
                if (!saved.isEmpty()) {
                    builder.setNeutralButton("Share hasil", (dialog, which) ->
                            shareImages(activity, saved));
                }
                builder.show();
            });
        }, "piko-mega-extra-face-process");
        thread.setDaemon(true);
        thread.start();
    }

    private static Uri processOneFaceImage(Activity activity, FacePlan plan) throws Exception {
        byte[] raw = MegaExtraActions.readAll(activity, plan.uri, 40L * 1024L * 1024L);
        if (raw == null) return null;
        boolean jpeg = raw.length > 2
                && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xD8;
        String outName = cleanName(plan.name);
        if (plan.faces == 0 && jpeg) {
            // Lossless path: strip EXIF segments, keep pixels byte-identical.
            return saveImage(activity, outName, "image/jpeg", MegaMedia.scrubExif(raw));
        }
        Bitmap bitmap = decodeForFace(activity, plan.uri, 2560);
        if (bitmap == null) return null;
        try {
            Bitmap mutable = bitmap.copy(Bitmap.Config.ARGB_8888, true);
            if (mutable != bitmap) bitmap.recycle();
            if (mutable == null) return null;
            try {
                for (Rect box : detectFaces(mutable)) {
                    pixelate(mutable, box);
                }
                // Re-encode: no EXIF/metadata survives a fresh JPEG encode.
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                mutable.compress(Bitmap.CompressFormat.JPEG, 92, out);
                return saveImage(activity, outName, "image/jpeg", out.toByteArray());
            } finally {
                mutable.recycle();
            }
        } catch (Throwable failure) {
            if (!bitmap.isRecycled()) bitmap.recycle();
            throw failure;
        }
    }

    private static String cleanName(String name) {
        String base = name == null ? "gambar" : name;
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        base = base.replaceAll("[^A-Za-z0-9._-]", "_");
        if (base.isEmpty()) base = "gambar";
        return base + "-clean-" + System.currentTimeMillis() % 100000 + ".jpg";
    }

    private static String displayName(Activity activity, Uri uri) {
        String name = null;
        try (android.database.Cursor cursor = activity.getContentResolver().query(
                uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                name = cursor.getString(0);
            }
        } catch (Throwable ignored) { }
        if (name == null || name.isEmpty()) {
            String segment = uri.getLastPathSegment();
            name = segment == null ? "gambar" : segment;
        }
        return name;
    }

    private static Uri saveImage(
            Activity activity, String name, String mime, byte[] bytes) throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/piko-clean");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = activity.getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri != null) {
                try (OutputStream out = activity.getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new IllegalStateException("Output tidak terbuka");
                    out.write(bytes);
                }
                values.clear();
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                activity.getContentResolver().update(uri, values, null, null);
                return uri;
            }
        }
        File folder = new File(
                activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "piko-clean");
        if (!folder.isDirectory() && !folder.mkdirs()) return null;
        File file = new File(folder, name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
        return Uri.fromFile(file);
    }

    private static void shareImages(Activity activity, List<Uri> uris) {
        try {
            Intent intent;
            if (uris.size() == 1) {
                intent = new Intent(Intent.ACTION_SEND);
                intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
            } else {
                intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
                intent.putParcelableArrayListExtra(
                        Intent.EXTRA_STREAM, new ArrayList<>(uris));
            }
            intent.setType("image/jpeg");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(intent, "Share hasil bersih"));
        } catch (Throwable ignored) {
            Utils.showToastShort("Share tidak terbuka; file ada di Download/piko-clean");
        }
    }

    /** Decode downsampled to maxEdge and apply EXIF rotation. */
    private static Bitmap decodeForFace(Activity activity, Uri uri, int maxEdge)
            throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
            if (input == null) return null;
            BitmapFactory.decodeStream(input, null, bounds);
        }
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) {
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
        } catch (Throwable ignored) { }
        if (rotation == 0) return bitmap;
        Matrix matrix = new Matrix();
        matrix.postRotate(rotation);
        Bitmap rotated = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        return rotated;
    }

    /**
     * Framework FaceDetector boxes (frontal faces). Width must be even and
     * the bitmap RGB_565, per the FaceDetector contract.
     */
    static List<Rect> detectFaces(Bitmap source) {
        List<Rect> boxes = new ArrayList<>();
        if (source == null || source.getWidth() < 32 || source.getHeight() < 32) {
            return boxes;
        }
        int width = source.getWidth() % 2 == 0
                ? source.getWidth() : source.getWidth() - 1;
        Bitmap rgb565 = Bitmap.createBitmap(
                source, 0, 0, width, source.getHeight(), null, false)
                .copy(Bitmap.Config.RGB_565, false);
        if (rgb565 == null) return boxes;
        try {
            FaceDetector detector = new FaceDetector(
                    rgb565.getWidth(), rgb565.getHeight(), MAX_FACES_PER_IMAGE);
            FaceDetector.Face[] faces = new FaceDetector.Face[MAX_FACES_PER_IMAGE];
            int found = detector.findFaces(rgb565, faces);
            for (int i = 0; i < found; i++) {
                FaceDetector.Face face = faces[i];
                if (face == null || face.confidence() < 0.3f) continue;
                PointF midpoint = new PointF();
                face.getMidPoint(midpoint);
                float eyes = Math.max(8f, face.eyesDistance());
                int halfWidth = (int) (eyes * 1.25f);
                int top = (int) (midpoint.y - eyes * 1.15f);
                int bottom = (int) (midpoint.y + eyes * 1.85f);
                Rect box = new Rect(
                        Math.max(0, (int) midpoint.x - halfWidth),
                        Math.max(0, top),
                        Math.min(source.getWidth(), (int) midpoint.x + halfWidth),
                        Math.min(source.getHeight(), bottom));
                if (box.width() >= 8 && box.height() >= 8) boxes.add(box);
            }
        } catch (Throwable ignored) { }
        rgb565.recycle();
        return boxes;
    }

    /** Pixelate a region in place: shrink to ~10px wide, scale back up. */
    static void pixelate(Bitmap bitmap, Rect box) {
        Rect safe = new Rect(
                Math.max(0, box.left), Math.max(0, box.top),
                Math.min(bitmap.getWidth(), box.right),
                Math.min(bitmap.getHeight(), box.bottom));
        if (safe.width() < 4 || safe.height() < 4) return;
        Bitmap region = Bitmap.createBitmap(
                bitmap, safe.left, safe.top, safe.width(), safe.height());
        int smallWidth = Math.max(2, Math.min(10, safe.width() / 12));
        int smallHeight = Math.max(2,
                smallWidth * safe.height() / Math.max(1, safe.width()));
        Bitmap small = Bitmap.createScaledBitmap(region, smallWidth, smallHeight, true);
        Bitmap blown = Bitmap.createScaledBitmap(
                small, safe.width(), safe.height(), false);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawBitmap(blown, safe.left, safe.top, null);
        region.recycle();
        small.recycle();
        blown.recycle();
    }

    // ================= activity results =================

    /** Routed from NewXSettingsActivity.onUnhandledActivityResult. */
    public static boolean handleActivityResult(
            Activity activity, int requestCode, int resultCode, @Nullable Intent data) {
        if (requestCode != PICK_OCR_IMAGE_REQUEST_CODE
                && requestCode != PICK_OCR_VIDEO_REQUEST_CODE
                && requestCode != PICK_FACE_IMAGES_REQUEST_CODE) {
            return false;
        }
        if (resultCode != Activity.RESULT_OK || data == null) return true;
        try {
            if (requestCode == PICK_FACE_IMAGES_REQUEST_CODE) {
                List<Uri> uris = new ArrayList<>();
                ClipData clip = data.getClipData();
                if (clip != null) {
                    for (int i = 0; i < clip.getItemCount()
                            && uris.size() < MAX_FACE_BATCH; i++) {
                        Uri uri = clip.getItemAt(i).getUri();
                        if (uri != null) uris.add(uri);
                    }
                } else if (data.getData() != null) {
                    uris.add(data.getData());
                }
                if (uris.isEmpty()) {
                    Utils.showToastShort("Tidak ada gambar dipilih");
                } else {
                    planFaceBatch(activity, uris);
                }
                return true;
            }
            Uri uri = data.getData();
            if (uri == null) {
                Utils.showToastShort("Tidak ada file dipilih");
                return true;
            }
            if (requestCode == PICK_OCR_IMAGE_REQUEST_CODE) {
                Thread thread = new Thread(() -> {
                    try {
                        Bitmap bitmap = MegaOcr.decodeBitmap(activity, uri);
                        if (bitmap == null) throw new IllegalStateException("Gambar tidak terbaca");
                        activity.runOnUiThread(() -> ocrAndTranslate(activity, bitmap));
                    } catch (Throwable failure) {
                        activity.runOnUiThread(() -> Utils.showToastShort(
                                "Gambar gagal dibaca: " + failure.getClass().getSimpleName()));
                    }
                }, "piko-mega-extra-ocr-decode");
                thread.setDaemon(true);
                thread.start();
            } else {
                long second = pendingVideoFrameSecond;
                Thread thread = new Thread(() -> {
                    try {
                        Bitmap frame = videoFrame(activity, uri, second);
                        activity.runOnUiThread(() -> ocrAndTranslate(activity, frame));
                    } catch (Throwable failure) {
                        activity.runOnUiThread(() -> Utils.showToastShort(
                                "Frame video gagal: " + failure.getClass().getSimpleName()));
                    }
                }, "piko-mega-extra-ocr-video");
                thread.setDaemon(true);
                thread.start();
            }
        } catch (Throwable ignored) {
            Utils.showToastShort(String.format(Locale.ROOT, "Gagal memproses pilihan file"));
        }
        return true;
    }
}
