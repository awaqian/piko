/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.shared.Utils;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Mega media features P / U / V / W (see piko-re-fitur-gila-2026-12-18 and
 * piko-media-chat-tanpa-kuota-2026-12-18).
 *
 * <p>P (group-chat media harvest): the foundation that exists today is a passive
 * OkHttp capture interceptor. It extracts media URLs (pbs/video/abs/ton.twimg.com,
 * ton.x.com xchat_media blobs, legacy_media_url_https) out of JSON/text responses
 * into a local store, without any obfuscated hook. {@link #buildManifest()} turns
 * that store into the manifest the VM harvester (tools/xchat-manifest-harvest)
 * consumes, and {@link #exportSealedManifest(String)} encrypts it to the VM's
 * public key so it can travel over an untrusted channel.
 *
 * <p>HONEST LIMITS, do not paper over these:
 * <ul>
 *   <li>XChat media blobs are libsodium secretstream XChaCha20-Poly1305 ciphertext
 *       keyed by the conversation key (ckey) of that event's key version. There is
 *       no per-media key; media_hash_key is only a blob identity. The ckey lives
 *       inside the decrypted event, so capturing it needs a post-decryption hook
 *       that does NOT exist yet. Until that hook calls
 *       {@link #registerCkeyVersion(String, int, String)}, the manifest's
 *       ckeyVersions array is EMPTY and xchat blobs in it cannot be decrypted
 *       anywhere. Nothing here invents a ckey.</li>
 *   <li>Spike 1 unproven: whether ton.x.com serves a private xchat blob to the VM
 *       with no X session at all (401/403 would mean an authenticated route is
 *       required; exporting phone cookies/auth headers is rejected by design).</li>
 *   <li>Spike 2 unproven: the exact secretstream plaintext chunk size. The VM
 *       harvester auto-trials candidate sizes; a test vector must confirm it.</li>
 *   <li>Deviation from the design report: the report recommends an X25519 sealed
 *       box (libsodium crypto_box_seal / age). Android's platform crypto has no
 *       X25519 sealed box, so the manifest is sealed with ephemeral ECDH P-256 +
 *       HKDF-SHA256 + AES-256-GCM instead. Same shape (only the VM private key
 *       opens it), different curve. The VM side mirrors this exactly.</li>
 * </ul>
 *
 * <p>U (bulk download/export): {@link #downloadAllCaptured(Context)} queues every
 * captured URL into Downloads/piko-bulk with dedupe and skip-existing resume, and
 * drops a manifest .txt/.json next to the files. Legacy/twimg URLs download as
 * plain media; xchat blob URLs, if the server serves them at all without a
 * session, arrive as ciphertext and still need the ckey + VM decryptor.
 *
 * <p>V (vault + EXIF scrub): {@link #scrubExif(byte[])} strips EXIF APP1 segments
 * from a JPEG. The vault stores files AES-256-GCM-encrypted under an
 * AndroidKeyStore key (alias {@code piko_media_vault}) in filesDir/vault.
 *
 * <p>W (offline text-only): when enabled, the interceptor answers media-host
 * requests with a synthetic 204 instead of spending quota. The relay host itself
 * is never blocked for API traffic, but a relayed request whose relay target is a
 * media host is blocked too, otherwise text-only would be a no-op whenever the
 * Swiss relay is on (the bytes still cross the phone connection).
 *
 * <p>All four settings default to false. The interceptor is inert (plain proceed)
 * while P, U and W are all off.
 */
public final class MegaMedia {
    private static final String TAG = "piko-mega";

    // Setting IDs (registered by the settings patch; defaults are all false).
    public static final String SETTING_GROUP_MEDIA_HARVEST = "newx.advanced.mega_group_media_harvest"; // P
    public static final String SETTING_BULK_DOWNLOAD_EXPORT = "newx.advanced.mega_bulk_download_export"; // U
    public static final String SETTING_MEDIA_VAULT_EXIF = "newx.advanced.mega_media_vault_exif"; // V
    public static final String SETTING_OFFLINE_TEXT_ONLY = "newx.advanced.mega_offline_text_only"; // W

    private static final String PREFS_NAME = "piko_mega_media";
    private static final String PREFS_KEY_CAPTURED = "captured_media_json";
    private static final int MAX_CAPTURED = 5000;
    private static final long PEEK_LIMIT_BYTES = 2L * 1024 * 1024;

    private static final String RELAY_HOST = "x-relay-ch.goldss1.workers.dev";
    private static final String VAULT_KEY_ALIAS = "piko_media_vault";
    private static final String MANIFEST_SCHEMA = "piko.mega.manifest/1";
    private static final String SEALED_SCHEMA = "piko.mega.sealed-manifest/1";
    private static final String SEALED_ALG = "ECDH-P256+HKDF-SHA256+AES-256-GCM";
    private static final String HKDF_INFO = "piko-mega-manifest-v1";

    private static final Pattern MEDIA_URL_PATTERN = Pattern.compile(
            "https?://(?:pbs|video|abs|ton)\\.twimg\\.com/[^\\s\"'\\\\<>]+"
                    + "|https?://ton\\.x\\.com/i/ton/data/xchat_media/[^\\s\"'\\\\<>]+");
    private static final Pattern LEGACY_URL_PATTERN = Pattern.compile(
            "\"legacy_media_url_https\"\\s*:\\s*\"([^\"]+)\"");

    /** Captured media by URL, insertion ordered. Guarded by {@link #STORE_LOCK}. */
    private static final Map<String, JSONObject> CAPTURED = new LinkedHashMap<>();
    private static boolean storeLoaded;
    private static final Object STORE_LOCK = new Object();

    /**
     * Conversation keys handed over by the future post-decryption hook, keyed by
     * conversationId + "@" + keyVersion. Memory only, never persisted, wiped after
     * a sealed export. Empty until that hook exists.
     */
    private static final Map<String, JSONObject> CKEY_VERSIONS = new LinkedHashMap<>();

    private MegaMedia() {
    }

    // ---------------------------------------------------------------- settings

    private static boolean setting(String id) {
        try {
            if (!SettingsRegistry.isLoaded()) {
                SettingsRegistry.load();
            }
            return SettingsRegistry.getBooleanOrDefault(id, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isGroupMediaHarvestEnabled() {
        return setting(SETTING_GROUP_MEDIA_HARVEST);
    }

    public static boolean isBulkDownloadExportEnabled() {
        return setting(SETTING_BULK_DOWNLOAD_EXPORT);
    }

    public static boolean isMediaVaultExifEnabled() {
        return setting(SETTING_MEDIA_VAULT_EXIF);
    }

    public static boolean isOfflineTextOnlyEnabled() {
        return setting(SETTING_OFFLINE_TEXT_ONLY);
    }

    // ------------------------------------------------------------- interceptor

    /**
     * The one interceptor MegaFeatures installs. Order inside: W block first (never
     * spend quota on media in text-only mode), then proceed, then P/U capture from
     * the response. Capture failures never break the app's response.
     */
    public static final Interceptor INTERCEPTOR = chain -> {
        Request request = chain.request();
        String host = request.url().host().toLowerCase(Locale.ROOT);

        if (isOfflineTextOnlyEnabled() && isBlockedMediaRequest(host, request.url().encodedPath())) {
            return new Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(204)
                    .message("piko text-only: media blocked")
                    .body(ResponseBody.create("", MediaType.get("text/plain")))
                    .build();
        }

        Response response = chain.proceed(request);

        if (isGroupMediaHarvestEnabled() || isBulkDownloadExportEnabled()) {
            try {
                captureFromResponse(response, sourceOf(request));
            } catch (Throwable t) {
                Log.w(TAG, "media capture failed", t);
            }
        }
        return response;
    };

    private static boolean isMediaHost(String host) {
        return host.equals("pbs.twimg.com")
                || host.equals("video.twimg.com")
                || host.equals("abs.twimg.com")
                || host.equals("ton.twimg.com")
                || host.equals("ton.x.com");
    }

    private static boolean isBlockedMediaRequest(String host, String encodedPath) {
        if (isMediaHost(host)) {
            return true;
        }
        // Relay host passes for API traffic; a relayed media target still costs
        // phone quota, so it is blocked in text-only mode.
        if (RELAY_HOST.equals(host) && encodedPath != null) {
            String path = encodedPath.toLowerCase(Locale.ROOT);
            int marker = path.indexOf("/__relay/");
            if (marker >= 0) {
                String rest = path.substring(marker + "/__relay/".length());
                int slash = rest.indexOf('/');
                String target = slash >= 0 ? rest.substring(0, slash) : rest;
                return isMediaHost(target);
            }
        }
        return false;
    }

    private static void captureFromResponse(Response response, String source) {
        ResponseBody body = response.body();
        if (body == null) {
            return;
        }
        MediaType type = body.contentType();
        String typeText = type == null ? "" : type.toString().toLowerCase(Locale.ROOT);
        if (!typeText.contains("json") && !typeText.contains("text")) {
            return;
        }
        ResponseBody peeked = response.peekBody(PEEK_LIMIT_BYTES);
        if (peeked == null) {
            return;
        }
        String text;
        try {
            text = peeked.string();
        } catch (Exception e) {
            return;
        }
        if (text == null || text.isEmpty()) {
            return;
        }
        // X JSON escapes slashes in URLs; normalise once so one regex sees them all.
        String normalised = text.replace("\\/", "/");
        List<String> found = new ArrayList<>();
        Matcher media = MEDIA_URL_PATTERN.matcher(normalised);
        while (media.find()) {
            found.add(trimUrlTail(media.group()));
        }
        Matcher legacy = LEGACY_URL_PATTERN.matcher(normalised);
        while (legacy.find()) {
            found.add(trimUrlTail(legacy.group(1)));
        }
        if (!found.isEmpty()) {
            recordCaptured(found, source);
        }
    }

    private static String trimUrlTail(String url) {
        int end = url.length();
        while (end > 0 && ")],.;".indexOf(url.charAt(end - 1)) >= 0) {
            end--;
        }
        return url.substring(0, end);
    }

    private static String kindOf(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains("ton.x.com/i/ton/data/xchat_media/")) {
            return "xchat_blob_ciphertext";
        }
        if (lower.contains("://ton.twimg.com/")) {
            return "ton";
        }
        if (lower.contains("://video.twimg.com/")) {
            return "video";
        }
        return "image";
    }

    // ------------------------------------------------------------------- store

    private static SharedPreferences prefs() {
        Context context = Utils.getContext();
        if (context == null) {
            return null;
        }
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** Caller must hold {@link #STORE_LOCK}. */
    private static void ensureStoreLoadedLocked() {
        if (storeLoaded) {
            return;
        }
        storeLoaded = true;
        SharedPreferences prefs = prefs();
        if (prefs == null) {
            return;
        }
        String raw = prefs.getString(PREFS_KEY_CAPTURED, null);
        if (raw == null || raw.isEmpty()) {
            return;
        }
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject entry = array.optJSONObject(i);
                if (entry == null) {
                    continue;
                }
                String url = entry.optString("url", "");
                if (!url.isEmpty()) {
                    CAPTURED.put(url, entry);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "captured store unreadable, starting empty", e);
        }
    }

    /** Caller must hold {@link #STORE_LOCK}. */
    private static void persistStoreLocked() {
        SharedPreferences prefs = prefs();
        if (prefs == null) {
            return;
        }
        JSONArray array = new JSONArray();
        for (JSONObject entry : CAPTURED.values()) {
            array.put(entry);
        }
        prefs.edit().putString(PREFS_KEY_CAPTURED, array.toString()).apply();
    }

    private static void recordCaptured(List<String> urls, String source) {
        synchronized (STORE_LOCK) {
            ensureStoreLoadedLocked();
            boolean changed = false;
            for (String url : urls) {
                if (url == null || url.isEmpty()) {
                    continue;
                }
                JSONObject existing = CAPTURED.get(url);
                if (existing != null) {
                    // Backfill the source on entries captured before tagging.
                    if (source != null && !source.isEmpty()
                            && existing.optString("source", "").isEmpty()) {
                        try {
                            existing.put("source", source);
                            changed = true;
                        } catch (Exception ignored) { }
                    }
                    continue;
                }
                JSONObject entry = new JSONObject();
                try {
                    entry.put("url", url);
                    entry.put("kind", kindOf(url));
                    entry.put("captured_at", System.currentTimeMillis());
                    if (source != null && !source.isEmpty()) {
                        entry.put("source", source);
                    }
                } catch (Exception ignored) {
                    continue;
                }
                CAPTURED.put(url, entry);
                changed = true;
            }
            // FIFO cap: drop the oldest captures first.
            while (CAPTURED.size() > MAX_CAPTURED) {
                String oldest = CAPTURED.keySet().iterator().next();
                CAPTURED.remove(oldest);
                changed = true;
            }
            if (changed) {
                persistStoreLocked();
            }
        }
    }

    public static List<String> capturedUrls() {
        synchronized (STORE_LOCK) {
            ensureStoreLoadedLocked();
            return new ArrayList<>(CAPTURED.keySet());
        }
    }

    public static int capturedCount() {
        synchronized (STORE_LOCK) {
            ensureStoreLoadedLocked();
            return CAPTURED.size();
        }
    }

    public static void clearCaptured() {
        synchronized (STORE_LOCK) {
            ensureStoreLoadedLocked();
            CAPTURED.clear();
            persistStoreLocked();
        }
    }

    /**
     * Source operation of the request that carried the media (GraphQL
     * operation name from the path, e.g. TweetDetail / UserMedia /
     * HomeTimeline), used to group captures per thread/profile. Only the
     * operation name is stored, never the full URL or query.
     */
    private static String sourceOf(Request request) {
        try {
            String path = request.url().encodedPath();
            if (path == null || path.isEmpty()) return "";
            int slash = path.lastIndexOf('/');
            String last = slash >= 0 ? path.substring(slash + 1) : path;
            return last.replaceAll("[^A-Za-z0-9._-]", "_");
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Copies of captured entries (url/kind/captured_at/source), oldest first. */
    public static List<JSONObject> capturedEntries() {
        synchronized (STORE_LOCK) {
            ensureStoreLoadedLocked();
            List<JSONObject> entries = new ArrayList<>();
            for (JSONObject entry : CAPTURED.values()) {
                try {
                    entries.add(new JSONObject(entry.toString()));
                } catch (Exception ignored) { }
            }
            return entries;
        }
    }

    /**
     * Downloads a subset of captured URLs (one thread/profile group) into
     * Downloads/piko-bulk/<folderName> with manifest.txt/.json beside the
     * files. Same resume/dedupe rules as downloadAllCaptured.
     * Returns how many URLs were queued.
     */
    public static int downloadCapturedSubset(
            Context context, List<String> urls, String folderName) {
        final Context appContext = context != null ? context.getApplicationContext() : Utils.getContext();
        final List<String> queued = urls == null ? new ArrayList<>() : new ArrayList<>(urls);
        final String safeFolder = folderName == null || folderName.isEmpty()
                ? "subset" : folderName.replaceAll("[^A-Za-z0-9._-]", "_");
        Thread thread = new Thread(() -> {
            File parent = bulkFolder(appContext);
            if (parent == null) {
                Log.w(TAG, "subset download: no writable folder");
                return;
            }
            File folder = new File(parent, safeFolder);
            if (!folder.isDirectory() && !folder.mkdirs()) {
                Log.w(TAG, "subset download: cannot create " + folder);
                return;
            }
            int done = 0;
            int skipped = 0;
            int failed = 0;
            for (String url : queued) {
                File target = new File(folder, bulkFileName(url));
                if (target.isFile() && target.length() > 0) {
                    skipped++;
                    continue;
                }
                if (downloadOne(url, target)) {
                    done++;
                } else {
                    failed++;
                }
            }
            writeSubsetManifests(folder, queued);
            Log.i(TAG, "subset download finished: done=" + done
                    + " skipped=" + skipped + " failed=" + failed
                    + " folder=" + folder.getAbsolutePath());
        }, "piko-mega-subset");
        thread.setDaemon(true);
        thread.start();
        return queued.size();
    }

    private static void writeSubsetManifests(File folder, List<String> urls) {
        try {
            StringBuilder txt = new StringBuilder();
            JSONArray array = new JSONArray();
            for (String url : urls) {
                txt.append(url).append('\n');
                JSONObject item = new JSONObject();
                item.put("url", url);
                item.put("kind", kindOf(url));
                item.put("file", bulkFileName(url));
                array.put(item);
            }
            JSONObject manifest = new JSONObject();
            manifest.put("schema", "piko.mega.subset-manifest/1");
            manifest.put("generated_at", System.currentTimeMillis());
            manifest.put("folder", folder.getName());
            manifest.put("media", array);
            try (FileOutputStream out = new FileOutputStream(new File(folder, "manifest.txt"))) {
                out.write(txt.toString().getBytes(StandardCharsets.UTF_8));
            }
            try (FileOutputStream out = new FileOutputStream(new File(folder, "manifest.json"))) {
                out.write(manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "subset manifest export failed", e);
        }
    }

    // ---------------------------------------------------------------- manifest

    /**
     * Seam for the future post-decryption hook: once piko can read a decrypted
     * XChat event, it hands the conversation key for that key version over here.
     * Until then nothing calls this and the manifest carries no ckey. Memory only;
     * never written to preferences or disk in plaintext.
     */
    public static void registerCkeyVersion(String conversationId, int keyVersion, String ckeyBase64) {
        if (conversationId == null || ckeyBase64 == null || ckeyBase64.isEmpty()) {
            return;
        }
        synchronized (CKEY_VERSIONS) {
            JSONObject entry = new JSONObject();
            try {
                entry.put("conversation_id", conversationId);
                entry.put("key_version", keyVersion);
                entry.put("ckey_b64", ckeyBase64);
            } catch (Exception ignored) {
                return;
            }
            CKEY_VERSIONS.put(conversationId + "@" + keyVersion, entry);
        }
    }

    public static void wipeCkeyVersions() {
        synchronized (CKEY_VERSIONS) {
            CKEY_VERSIONS.clear();
        }
    }

    /**
     * Manifest for the VM harvester: every captured media URL plus the ckey
     * versions registered so far (empty until the post-decryption hook exists).
     * Treat the result as a group key whenever ckeyVersions is non-empty: never
     * log it, never send it unsealed.
     */
    public static JSONObject buildManifest() {
        JSONObject manifest = new JSONObject();
        try {
            manifest.put("schema", MANIFEST_SCHEMA);
            manifest.put("generated_at", System.currentTimeMillis());

            JSONArray media = new JSONArray();
            synchronized (STORE_LOCK) {
                ensureStoreLoadedLocked();
                for (JSONObject entry : CAPTURED.values()) {
                    media.put(new JSONObject(entry.toString()));
                }
            }
            manifest.put("media", media);

            JSONArray ckeys = new JSONArray();
            synchronized (CKEY_VERSIONS) {
                for (JSONObject entry : CKEY_VERSIONS.values()) {
                    ckeys.put(new JSONObject(entry.toString()));
                }
            }
            manifest.put("ckeyVersions", ckeys);
            if (ckeys.length() == 0) {
                manifest.put("ckey_note",
                        "EMPTY: post-decryption hook not implemented yet, no conversation "
                                + "key captured. xchat_blob_ciphertext entries cannot be "
                                + "decrypted without it; legacy/twimg entries can.");
            }

            JSONObject spikes = new JSONObject();
            spikes.put("blob_access_without_session", "unproven");
            spikes.put("secretstream_chunk_size", "unproven");
            manifest.put("spikes", spikes);
        } catch (Exception e) {
            Log.w(TAG, "buildManifest failed", e);
        }
        return manifest;
    }

    /**
     * Seals {@link #buildManifest()} to the VM's P-256 public key (SPKI, base64)
     * and writes it to filesDir. Deviation from the design report's X25519 sealed
     * box: Android platform crypto has no such primitive, so this is ephemeral
     * ECDH P-256 + HKDF-SHA256(info="piko-mega-manifest-v1") + AES-256-GCM.
     * Registered ckeys are wiped from memory after sealing, success or failure.
     */
    public static File exportSealedManifest(String vmPublicKeyBase64) throws Exception {
        Context context = Utils.getContext();
        if (context == null) {
            throw new IllegalStateException("no application context yet");
        }
        try {
            byte[] spki = Base64.decode(vmPublicKeyBase64, Base64.DEFAULT);
            ECPublicKey vmKey = (ECPublicKey) KeyFactory.getInstance("EC")
                    .generatePublic(new X509EncodedKeySpec(spki));

            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
            KeyPair ephemeral = generator.generateKeyPair();

            KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
            agreement.init(ephemeral.getPrivate());
            agreement.doPhase(vmKey, true);
            byte[] shared = agreement.generateSecret();
            byte[] aesKey = hkdfSha256(shared, HKDF_INFO.getBytes(StandardCharsets.UTF_8), 32);
            Arrays.fill(shared, (byte) 0);

            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
                    new GCMParameterSpec(128, iv));
            Arrays.fill(aesKey, (byte) 0);
            byte[] plaintext = buildManifest().toString().getBytes(StandardCharsets.UTF_8);
            byte[] ciphertext = cipher.doFinal(plaintext);
            Arrays.fill(plaintext, (byte) 0);

            JSONObject sealed = new JSONObject();
            sealed.put("schema", SEALED_SCHEMA);
            sealed.put("alg", SEALED_ALG);
            sealed.put("ephemeral_pubkey_spki_b64",
                    Base64.encodeToString(ephemeral.getPublic().getEncoded(), Base64.NO_WRAP));
            sealed.put("iv_b64", Base64.encodeToString(iv, Base64.NO_WRAP));
            sealed.put("ciphertext_b64", Base64.encodeToString(ciphertext, Base64.NO_WRAP));
            sealed.put("note",
                    "ECDH P-256 stand-in for the report's X25519 sealed box; "
                            + "only the VM private key opens this.");

            File out = new File(context.getFilesDir(),
                    "piko-mega-manifest-" + System.currentTimeMillis() + ".json");
            try (FileOutputStream stream = new FileOutputStream(out)) {
                stream.write(sealed.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            return out;
        } finally {
            wipeCkeyVersions();
        }
    }

    /** HKDF-SHA256 with zero salt, matching tools/xchat-manifest-harvest/harvest.py. */
    private static byte[] hkdfSha256(byte[] ikm, byte[] info, int length) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        ByteArrayOutputStream okm = new ByteArrayOutputStream();
        byte[] previous = new byte[0];
        int counter = 1;
        while (okm.size() < length) {
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(previous);
            mac.update(info);
            mac.update((byte) counter++);
            previous = mac.doFinal();
            okm.write(previous);
        }
        Arrays.fill(prk, (byte) 0);
        return Arrays.copyOf(okm.toByteArray(), length);
    }

    // ------------------------------------------------------- U: bulk download

    /**
     * Queues every captured URL for download into Downloads/piko-bulk on a
     * background thread. Dedupe is by URL (the store) and by filename hash;
     * existing non-empty files are skipped, so re-running resumes. No auth
     * headers are attached: twimg/legacy media is public, and an xchat blob that
     * needs a session will fail here exactly like it would on the VM (spike 1).
     * A manifest .txt and .json are written into the same folder.
     */
    /** Returns how many captured URLs were queued for download. */
    public static int downloadAllCaptured(Context context) {
        final Context appContext = context != null ? context.getApplicationContext() : Utils.getContext();
        final List<String> urls = capturedUrls();
        Thread thread = new Thread(() -> {
            File folder = bulkFolder(appContext);
            if (folder == null) {
                Log.w(TAG, "bulk download: no writable folder");
                return;
            }
            int done = 0;
            int skipped = 0;
            int failed = 0;
            for (String url : urls) {
                File target = new File(folder, bulkFileName(url));
                if (target.isFile() && target.length() > 0) {
                    skipped++;
                    continue;
                }
                if (downloadOne(url, target)) {
                    done++;
                } else {
                    failed++;
                }
            }
            writeBulkManifests(folder, urls);
            Log.i(TAG, "bulk download finished: done=" + done
                    + " skipped=" + skipped + " failed=" + failed
                    + " folder=" + folder.getAbsolutePath());
        }, "piko-mega-bulk");
        thread.setDaemon(true);
        thread.start();
        return urls.size();
    }

    /**
     * Entry point for the Settings action: writes manifest.txt + manifest.json
     * for every captured URL into Downloads/piko-bulk without downloading.
     * Returns the captured count, or -1 when no writable folder exists.
     * XChat ton.x.com entries stay ciphertext URLs; nothing here decrypts them.
     */
    public static int exportManifest(Context context) {
        Context appContext = context != null ? context.getApplicationContext() : Utils.getContext();
        List<String> urls = capturedUrls();
        File folder = bulkFolder(appContext);
        if (folder == null) {
            return -1;
        }
        writeBulkManifests(folder, urls);
        return urls.size();
    }

    private static File bulkFolder(Context context) {
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File folder = downloads != null ? new File(downloads, "piko-bulk") : null;
        if (folder != null && (folder.isDirectory() || folder.mkdirs())) {
            return folder;
        }
        if (context != null) {
            File fallback = new File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "piko-bulk");
            if (fallback.isDirectory() || fallback.mkdirs()) {
                return fallback;
            }
        }
        return null;
    }

    private static String bulkFileName(String url) {
        String path = url;
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        String name = path.substring(path.lastIndexOf('/') + 1);
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            name = "media";
        }
        // Short URL hash keeps same-named files from different posts apart and
        // makes skip-existing resume stable across runs.
        return name + "-" + shortHash(url);
    }

    private static String shortHash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                hex.append(String.format(Locale.ROOT, "%02x", digest[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static boolean downloadOne(String url, File target) {
        File part = new File(target.getParentFile(), target.getName() + ".part");
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(60000);
            connection.setInstanceFollowRedirects(true);
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "bulk download HTTP " + code + " for " + url);
                return false;
            }
            try (InputStream in = connection.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            }
            if (part.length() == 0) {
                part.delete();
                return false;
            }
            return part.renameTo(target);
        } catch (Exception e) {
            Log.w(TAG, "bulk download failed for " + url, e);
            part.delete();
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static void writeBulkManifests(File folder, List<String> urls) {
        try {
            StringBuilder txt = new StringBuilder();
            for (String url : urls) {
                txt.append(url).append('\n');
            }
            try (FileOutputStream out = new FileOutputStream(new File(folder, "manifest.txt"))) {
                out.write(txt.toString().getBytes(StandardCharsets.UTF_8));
            }
            try (FileOutputStream out = new FileOutputStream(new File(folder, "manifest.json"))) {
                out.write(buildManifest().toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "bulk manifest export failed", e);
        }
    }

    // ------------------------------------------------------------ V: EXIF/vault

    /**
     * Removes EXIF APP1 segments from a JPEG (GPS, device, timestamps). XMP APP1
     * and every other segment are kept byte-for-byte; anything that is not a
     * well-formed JPEG is returned unchanged.
     */
    public static byte[] scrubExif(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4
                || (jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8) {
            return jpeg;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length);
        out.write(jpeg, 0, 2); // SOI
        int pos = 2;
        while (pos + 4 <= jpeg.length) {
            if ((jpeg[pos] & 0xFF) != 0xFF) {
                break; // malformed; copy the rest verbatim below
            }
            int marker = jpeg[pos + 1] & 0xFF;
            if (marker == 0xDA) { // SOS: entropy data follows, copy to end
                break;
            }
            if (marker == 0xD9) { // EOI
                break;
            }
            int segmentLength = ((jpeg[pos + 2] & 0xFF) << 8) | (jpeg[pos + 3] & 0xFF);
            if (segmentLength < 2 || pos + 2 + segmentLength > jpeg.length) {
                break;
            }
            boolean isExifApp1 = marker == 0xE1
                    && segmentLength >= 8
                    && jpeg[pos + 4] == 'E' && jpeg[pos + 5] == 'x'
                    && jpeg[pos + 6] == 'i' && jpeg[pos + 7] == 'f'
                    && jpeg[pos + 8] == 0 && jpeg[pos + 9] == 0;
            if (!isExifApp1) {
                out.write(jpeg, pos, 2 + segmentLength);
            }
            pos += 2 + segmentLength;
        }
        out.write(jpeg, pos, jpeg.length - pos);
        return out.toByteArray();
    }

    private static SecretKey vaultKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias(VAULT_KEY_ALIAS)) {
            return (SecretKey) keyStore.getKey(VAULT_KEY_ALIAS, null);
        }
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                VAULT_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build();
        javax.crypto.KeyGenerator generator =
                javax.crypto.KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(spec);
        return generator.generateKey();
    }

    private static File vaultDir(Context context) {
        File dir = new File(context.getFilesDir(), "vault");
        if (!dir.isDirectory()) {
            dir.mkdirs();
        }
        return dir;
    }

    private static String vaultFileName(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_") + ".enc";
    }

    /**
     * Stores bytes in the vault: AES-256-GCM under the AndroidKeyStore alias
     * {@code piko_media_vault}, file layout iv(12) || ciphertext+tag in
     * filesDir/vault. Returns the encrypted file.
     */
    public static File vaultStore(Context context, String name, byte[] data) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, vaultKey());
        byte[] iv = cipher.getIV();
        byte[] ciphertext = cipher.doFinal(data);
        File out = new File(vaultDir(context), vaultFileName(name));
        try (FileOutputStream stream = new FileOutputStream(out)) {
            stream.write(iv);
            stream.write(ciphertext);
        }
        return out;
    }

    /** Vault-store a JPEG with its EXIF stripped first (feature V's upload path). */
    public static File vaultStoreScrubbedJpeg(Context context, String name, byte[] jpeg) throws Exception {
        return vaultStore(context, name, scrubExif(jpeg));
    }

    public static List<String> vaultList(Context context) {
        List<String> names = new ArrayList<>();
        File[] files = vaultDir(context).listFiles();
        if (files != null) {
            for (File file : files) {
                String name = file.getName();
                if (name.endsWith(".enc")) {
                    names.add(name.substring(0, name.length() - ".enc".length()));
                }
            }
        }
        return names;
    }

    public static byte[] vaultDecrypt(Context context, String name) throws Exception {
        File file = new File(vaultDir(context), vaultFileName(name));
        byte[] raw;
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[64 * 1024];
            int read;
            while ((read = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
            }
            raw = buffer.toByteArray();
        }
        if (raw.length <= 12) {
            throw new IllegalStateException("vault file too short: " + name);
        }
        byte[] iv = Arrays.copyOfRange(raw, 0, 12);
        byte[] ciphertext = Arrays.copyOfRange(raw, 12, raw.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, vaultKey(), new GCMParameterSpec(128, iv));
        return cipher.doFinal(ciphertext);
    }
}
