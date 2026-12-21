/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.shared.Utils;

/**
 * AB cosmetics entry points (Advanced orders 750 and 753), gated by the AB
 * toggle {@code newx.advanced.mega_cosmetics_games_ocr} (order 718).
 *
 * <p>X 12.53 ships 31 launcher aliases {@code com.x.appicon.icon2..icon32}
 * (manifest {@code enabled=false}, target {@code com.x.android.main.MainActivity})
 * plus Grok voice components, also disabled in the manifest. The mega patch
 * used to flip all of them on at patch time, which produced dozens of
 * launcher icons and ignored the AB toggle. They are now switched at runtime
 * with {@link PackageManager#setComponentEnabledSetting}: exactly one
 * launcher component stays enabled, the chosen alias is enabled before
 * MainActivity is disabled, and X's own ComponentStateRepairReceiver (which
 * re-enables MainActivity only when no appicon alias is enabled) therefore
 * leaves a real selection alone across reboot/update.
 */
public final class MegaCosmeticsActions {
    private MegaCosmeticsActions() {
    }

    static final String AB_SETTING_ID = "newx.advanced.mega_cosmetics_games_ocr";
    private static final String APPICON_PREFIX = "com.x.appicon.";
    private static final String MAIN_ACTIVITY = "com.x.android.main.MainActivity";

    /** Grok voice components disabled in the X 12.53 manifest. */
    private static final String[] GROK_VOICE_COMPONENTS = {
            "ai.x.grok.voice.assistant.system.AssistantTrampolineActivity",
            "ai.x.grok.voice.assistant.system.GrokVoiceInteractionService",
            "ai.x.grok.voice.assistant.system.GrokVoiceInteractionSessionService",
            "ai.x.grok.voice.assistant.system.GrokRecognitionService",
            "ai.x.grok.voice.assistant.system.AssistantPermissionActivity",
    };

    /** Returns true when AB is on; otherwise tells the user and returns false. */
    static boolean requireAbEnabled() {
        if (MegaFeatures.enabled(AB_SETTING_ID, false)) return true;
        Utils.showToastShort("Enable \"Icons, Grok voice, games and OCR (AB)\" first");
        return false;
    }

    // ------------------------------------------------------------------ icon picker

    private static final class IconChoice {
        final String className;
        final String label;
        final Drawable icon;
        final boolean current;

        IconChoice(String className, String label, Drawable icon, boolean current) {
            this.className = className;
            this.label = label;
            this.icon = icon;
            this.current = current;
        }
    }

    /**
     * Every launcher component of this package (MainActivity + appicon
     * aliases), including disabled ones, with its current enabled state.
     * Discovered from PackageManager, never hard-coded, so new aliases in a
     * future X version appear automatically.
     */
    static List<IconChoice> launcherChoices(Activity activity) {
        PackageManager pm = activity.getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(activity.getPackageName());
        List<ResolveInfo> resolved = pm.queryIntentActivities(
                intent, PackageManager.MATCH_DISABLED_COMPONENTS);
        Map<String, IconChoice> byName = new LinkedHashMap<>();
        for (ResolveInfo info : resolved) {
            ActivityInfo ai = info.activityInfo;
            if (ai == null || ai.name == null) continue;
            if (!MAIN_ACTIVITY.equals(ai.name) && !ai.name.startsWith(APPICON_PREFIX)) continue;
            if (byName.containsKey(ai.name)) continue;
            boolean current = isEffectivelyEnabled(pm, activity.getPackageName(), ai);
            String label = MAIN_ACTIVITY.equals(ai.name)
                    ? "Default X icon"
                    : "Icon " + ai.name.substring(APPICON_PREFIX.length());
            Drawable icon = null;
            try {
                icon = ai.loadIcon(pm);
            } catch (Throwable ignored) {
            }
            byName.put(ai.name, new IconChoice(ai.name, label, icon, current));
        }
        List<IconChoice> choices = new ArrayList<>(byName.values());
        choices.sort(Comparator
                .comparing((IconChoice c) -> !MAIN_ACTIVITY.equals(c.className))
                .thenComparingInt(c -> iconNumber(c.className))
                .thenComparing(c -> c.className));
        return choices;
    }

    private static int iconNumber(String className) {
        String tail = className.substring(className.lastIndexOf('.') + 1);
        String digits = tail.replaceAll("[^0-9]", "");
        try {
            return digits.isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(digits);
        } catch (NumberFormatException ignored) {
            return Integer.MAX_VALUE;
        }
    }

    /** Manifest default counts: aliases default disabled, MainActivity enabled. */
    private static boolean isEffectivelyEnabled(PackageManager pm, String pkg, ActivityInfo ai) {
        int state = pm.getComponentEnabledSetting(new ComponentName(pkg, ai.name));
        if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return true;
        if (state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED) {
            return false;
        }
        return ai.enabled;
    }

    /**
     * Switches the launcher icon to {@code selectedClassName}: enables the
     * selection first (so the package never has zero launcher entries and
     * X's repair receiver sees an enabled alias), then disables every other
     * launcher component. Rolls back to the previous states on failure and
     * verifies the result from PackageManager before reporting success.
     *
     * @return the class name now enabled, or null on failure
     */
    static String applyIcon(Activity activity, String selectedClassName) {
        PackageManager pm = activity.getPackageManager();
        String pkg = activity.getPackageName();
        List<IconChoice> choices = launcherChoices(activity);
        Map<String, Integer> previousStates = new LinkedHashMap<>();
        for (IconChoice choice : choices) {
            previousStates.put(choice.className,
                    pm.getComponentEnabledSetting(new ComponentName(pkg, choice.className)));
        }
        if (!previousStates.containsKey(selectedClassName)) return null;
        try {
            pm.setComponentEnabledSetting(new ComponentName(pkg, selectedClassName),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            for (IconChoice choice : choices) {
                if (choice.className.equals(selectedClassName)) continue;
                // Aliases back to their manifest default (disabled);
                // MainActivity must be explicitly disabled or it would
                // remain a second launcher entry next to the alias.
                int state = MAIN_ACTIVITY.equals(choice.className)
                        ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                        : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
                pm.setComponentEnabledSetting(new ComponentName(pkg, choice.className),
                        state, PackageManager.DONT_KILL_APP);
            }
        } catch (RuntimeException failure) {
            for (Map.Entry<String, Integer> entry : previousStates.entrySet()) {
                try {
                    pm.setComponentEnabledSetting(new ComponentName(pkg, entry.getKey()),
                            entry.getValue(), PackageManager.DONT_KILL_APP);
                } catch (RuntimeException ignored) {
                }
            }
            return null;
        }
        // Verify from the consumer side: exactly the selection is enabled.
        List<IconChoice> after = launcherChoices(activity);
        String enabled = null;
        for (IconChoice choice : after) {
            if (!choice.current) continue;
            if (enabled != null) return null; // more than one launcher entry
            enabled = choice.className;
        }
        return selectedClassName.equals(enabled) ? enabled : null;
    }

    /** Order 750 (AB): pick the launcher icon from X's own appicon aliases. */
    public static final class AppIconPickerAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireAbEnabled()) return;
            List<IconChoice> choices = launcherChoices(activity);
            if (choices.isEmpty()) {
                Utils.showToastShort("No X launcher icon aliases found in this build");
                return;
            }
            int density = (int) activity.getResources().getDisplayMetrics().density;
            ListView list = new ListView(activity);
            ArrayAdapter<IconChoice> adapter = new ArrayAdapter<IconChoice>(
                    activity, android.R.layout.simple_list_item_1, choices) {
                @Override
                public View getView(int position, View convertView, ViewGroup parent) {
                    LinearLayout row = new LinearLayout(activity);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setPadding(16 * density, 10 * density, 16 * density, 10 * density);
                    IconChoice choice = choices.get(position);
                    ImageView image = new ImageView(activity);
                    image.setLayoutParams(new LinearLayout.LayoutParams(40 * density, 40 * density));
                    if (choice.icon != null) image.setImageDrawable(choice.icon);
                    TextView text = new TextView(activity);
                    text.setText(choice.label + (choice.current ? "  (current)" : ""));
                    text.setTextSize(16);
                    text.setPadding(14 * density, 8 * density, 0, 0);
                    row.addView(image);
                    row.addView(text);
                    return row;
                }
            };
            list.setAdapter(adapter);
            AlertDialog dialog = new AlertDialog.Builder(activity)
                    .setTitle("App icon (AB)")
                    .setView(list)
                    .setNegativeButton("Cancel", null)
                    .create();
            list.setOnItemClickListener((parent, view, position, id) -> {
                IconChoice choice = choices.get(position);
                dialog.dismiss();
                if (choice.current) {
                    Utils.showToastShort(choice.label + " is already the launcher icon");
                    return;
                }
                String applied = applyIcon(activity, choice.className);
                Utils.showToastShort(applied != null
                        ? "Launcher icon set to " + choice.label
                                + ". The home screen may take a moment to refresh."
                        : "Could not switch launcher icon; previous icon kept");
            });
            dialog.show();
        }
    }

    // ------------------------------------------------------------------ Grok voice

    private static List<String> presentGrokVoiceComponents(Activity activity) {
        PackageManager pm = activity.getPackageManager();
        List<String> present = new ArrayList<>();
        for (String name : GROK_VOICE_COMPONENTS) {
            try {
                pm.getActivityInfo(new ComponentName(activity.getPackageName(), name),
                        PackageManager.MATCH_DISABLED_COMPONENTS);
                present.add(name);
                continue;
            } catch (PackageManager.NameNotFoundException ignored) {
            }
            try {
                pm.getServiceInfo(new ComponentName(activity.getPackageName(), name),
                        PackageManager.MATCH_DISABLED_COMPONENTS);
                present.add(name);
            } catch (PackageManager.NameNotFoundException ignored) {
                // Component renamed/removed in this X version; skip it.
            }
        }
        return present;
    }

    private static boolean isComponentEnabled(Activity activity, String className) {
        int state = activity.getPackageManager().getComponentEnabledSetting(
                new ComponentName(activity.getPackageName(), className));
        // Manifest default for every Grok voice component is disabled.
        return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    /** Enables or disables every present Grok voice component; returns how many changed. */
    static int setGrokVoiceEnabled(Activity activity, boolean enable) {
        PackageManager pm = activity.getPackageManager();
        int changed = 0;
        for (String name : presentGrokVoiceComponents(activity)) {
            if (isComponentEnabled(activity, name) == enable) continue;
            pm.setComponentEnabledSetting(
                    new ComponentName(activity.getPackageName(), name),
                    enable ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                    PackageManager.DONT_KILL_APP);
            changed++;
        }
        return changed;
    }

    /** Order 753 (AB): enable/disable the Grok voice assistant components. */
    public static final class GrokVoiceAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireAbEnabled()) return;
            List<String> present = presentGrokVoiceComponents(activity);
            if (present.isEmpty()) {
                Utils.showToastShort("No Grok voice components found in this X build");
                return;
            }
            StringBuilder body = new StringBuilder();
            int enabledCount = 0;
            for (String name : present) {
                boolean enabled = isComponentEnabled(activity, name);
                if (enabled) enabledCount++;
                body.append(enabled ? "[on]  " : "[off] ")
                        .append(name.substring(name.lastIndexOf('.') + 1))
                        .append('\n');
            }
            body.append("\nEnabling registers X as a voice assistant / recognition "
                    + "service candidate; Android still asks before making it the "
                    + "default assistant. Disabling restores the manifest default.");
            new AlertDialog.Builder(activity)
                    .setTitle("Grok voice components (AB) — " + enabledCount + "/"
                            + present.size() + " on")
                    .setMessage(body.toString().trim())
                    .setPositiveButton("Enable all", (dialog, which) -> {
                        int changed = setGrokVoiceEnabled(activity, true);
                        Utils.showToastShort("Grok voice components enabled (" + changed + " changed)");
                    })
                    .setNeutralButton("Disable all", (dialog, which) -> {
                        int changed = setGrokVoiceEnabled(activity, false);
                        Utils.showToastShort("Grok voice components disabled (" + changed + " changed)");
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }
}
