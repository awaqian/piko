package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import app.morphe.extension.crimera.settings.SettingsRegistry;

/**
 * Batch B (orders 800-819): curated Post details sheet over the model the
 * client already received. Read-only reflection over the timeline post
 * object (same surface Browse Tweet Object exposes raw), extracting only
 * the proven payload labels from the 12.53 RE report: exact inline counts,
 * expandedUrl, verifiedType, ContentDisclosure, media variants/bitRate,
 * poll bindings, withheld metadata, replied/quoted ids. No network, no
 * new request, nothing the server did not already send to this device.
 * Fields that are absent on a given surface are simply not shown.
 */
public final class MegaPostDetails {
    public static final String SETTING_ID = "newx.advanced.mega_post_details";

    private static final String[] KEYS = {
            "count", "expandedUrl", "verifiedType", "screenName", "repliedPostId",
            "quotedPost", "rePostedPost", "timestamp", "bitRate", "contentType",
            "isDownloadable", "hasPaidPromotionDisclosure", "disclosure",
            "withheld", "choice", "counts_are_final", "end_datetime",
            "sensitive", "altText", "alt_text", "entryId", "promoted",
            "feedbackPrompts", "clientEventInfo", "conversation", "edit",
            "viewCount", "bookmark", "quote", "favorite", "retweet", "reply",
    };

    private MegaPostDetails() {
    }

    public static boolean isEnabled() {
        try {
            return SettingsRegistry.getBooleanOrDefault(SETTING_ID, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void show(Activity activity, Object post) {
        String details = buildDetails(post);
        new AlertDialog.Builder(activity)
                .setTitle("Post details")
                .setMessage(details)
                .setPositiveButton("Copy", (dialog, which) -> copy(activity, details))
                .setNegativeButton("Close", null)
                .show();
    }

    private static void copy(Context context, String text) {
        ClipboardManager clipboard =
                (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Post details", text));
        }
    }

    static String buildDetails(Object post) {
        LinkedHashSet<String> lines = new LinkedHashSet<>();
        walk(post, 0, new IdentityHashMap<>(), lines, new int[]{0});
        StringBuilder out = new StringBuilder();
        if (lines.isEmpty()) {
            out.append("No detail fields found on this surface.\n");
            out.append("Try Browse Tweet Object for the raw model.");
            return out.toString();
        }
        for (String line : lines) {
            out.append(line).append('\n');
            if (out.length() > 12000) {
                out.append("… (truncated)");
                break;
            }
        }
        return out.toString().trim();
    }

    private static void walk(Object value, int depth,
                             IdentityHashMap<Object, Boolean> seen,
                             Set<String> lines, int[] budget) {
        if (value == null || depth > 5 || budget[0]++ > 4000) return;
        Class<?> type = value.getClass();
        if (value instanceof String || value instanceof Number
                || value instanceof Boolean || type.isEnum()) return;
        if (seen.put(value, Boolean.TRUE) != null) return;

        if (value instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (matches(key)) addLine(lines, key, entry.getValue());
                walk(entry.getValue(), depth + 1, seen, lines, budget);
            }
            return;
        }
        if (value instanceof Iterable) {
            for (Object item : (Iterable<?>) value) {
                walk(item, depth + 1, seen, lines, budget);
            }
            return;
        }
        if (type.isArray()) {
            int length = Math.min(Array.getLength(value), 50);
            for (int i = 0; i < length; i++) {
                walk(Array.get(value, i), depth + 1, seen, lines, budget);
            }
            return;
        }
        String className = type.getName();
        if (!className.startsWith("com.x.") && !className.startsWith("com.twitter.")) return;

        // Snowflake timestamp from a post-like id field, when present.
        for (Field field : allFields(type)) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            Object fieldValue;
            try {
                field.setAccessible(true);
                fieldValue = field.get(value);
            } catch (Throwable ignored) {
                continue;
            }
            String name = field.getName();
            if (matches(name) || matches(className)) {
                addLine(lines, simpleName(className) + "." + name, fieldValue);
            }
            if (name.equals("id") && fieldValue instanceof Number) {
                long id = ((Number) fieldValue).longValue();
                long millis = (id >> 22) + 1288834974657L;
                if (id > 100000000000L && millis > 1288834974657L
                        && millis < System.currentTimeMillis() + 86400000L) {
                    lines.add("snowflake time: " + new SimpleDateFormat(
                            "yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(millis)));
                }
            }
            walk(fieldValue, depth + 1, seen, lines, budget);
        }
    }

    private static List<Field> allFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> current = type; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) fields.add(field);
        }
        return fields;
    }

    private static boolean matches(String name) {
        String lower = name.toLowerCase(Locale.US);
        for (String key : KEYS) {
            if (lower.contains(key.toLowerCase(Locale.US))) return true;
        }
        return false;
    }

    private static void addLine(Set<String> lines, String key, Object value) {
        if (value == null) return;
        String text;
        if (value instanceof String || value instanceof Number
                || value instanceof Boolean || value.getClass().isEnum()) {
            text = String.valueOf(value);
        } else {
            text = String.valueOf(value);
            if (text.length() > 300) text = text.substring(0, 300) + "…";
        }
        if (!text.isEmpty() && !"null".equals(text)) lines.add(key + ": " + text);
    }

    private static String simpleName(String className) {
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }
}
