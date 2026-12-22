package app.morphe.extension.newx.mega;

import java.util.List;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.newx.featureswitches.FeatureSwitchStore;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;

/**
 * Coordinator for the RE feature pack (letters A-AD from the 2026-12-18
 * reverse-engineering reports). Flag presets are registered at app start
 * from the Advanced Piko toggles, so flag features need an app restart;
 * interceptor features read their toggle per request.
 */
public final class MegaFeatures {
    private MegaFeatures() { }

    private static boolean initialized;

    public static boolean enabled(String id, boolean defaultValue) {
        try {
            return SettingsRegistry.getBooleanOrDefault(id, defaultValue);
        } catch (RuntimeException ignored) {
            return defaultValue;
        }
    }

    private static String id(String suffix) {
        return "newx.advanced." + suffix;
    }

    private static void flag(String name, boolean value) {
        try {
            FeatureSwitchStore.registerPatchOverride(name, value);
        } catch (Throwable ignored) {
            // Conflicting override from another patch: user override wins anyway.
        }
    }

    private static void flags(boolean on, boolean value, String... names) {
        if (!on) return;
        for (String name : names) flag(name, value);
    }

    public static synchronized void init(android.content.Context context) {
        try {
            MegaPrivacy.init(context);
        } catch (Throwable ignored) { }
        init();
    }

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        try {
            // Mega init runs from XApplication.onCreate before the settings
            // startup hook. Install the host first so any SettingsRegistry
            // use below cannot half-load the registry (registrations in,
            // freeze failed) and crash the real load with duplicate IDs.
            app.morphe.extension.newx.settings.NewXSettingsHost.install();
            if (!SettingsRegistry.isLoaded()) SettingsRegistry.load();
        } catch (Throwable ignored) { }
        try {
            MegaPrivacy.init();
        } catch (Throwable ignored) { }
        try {
            MegaLocal.init();
        } catch (Throwable ignored) { }
        try {
            MegaQuota.init();
        } catch (Throwable ignored) { }
        try {
            // Batch C app-lock lifecycle hook; toggle read per resume.
            MegaBatchExtras.initAppLock();
            MegaExtra.init();
        } catch (Throwable ignored) { }

        // G: debug UI only, never internal endpoints.
        flags(enabled(id("mega_debug_menu"), false), true,
                "android_show_debug_menu", "sdk_debugger_enabled",
                "voice_mode_debug_menu_enabled");
        // J: Grok auto-translate (server may still refuse). Post auto-translate
        // flag is owned by the Translator patch; not duplicated here.
        flags(enabled(id("mega_grok_auto_translate"), false), true,
                "grok_translations_bio_auto_translation_is_enabled",
                "grok_translations_community_note_auto_translation_is_enabled",
                "grok_translations_notification_auto_translation_is_enabled",
                "grok_translations_poll_auto_translation_is_enabled",
                "user_auto_translate_language_enabled");
        // K: Grok Imagine entry points (quota server-checked).
        flags(enabled(id("mega_grok_imagine"), false), true,
                "grok_android_imagine_edit_image", "grok_android_imagine_make_video",
                "grok_android_imagine_cta_enabled", "grok_android_imagine_create_your_own_enabled",
                "imagine_precise_edit_enabled", "imagine_video_audio_enabled");
        // L: Spaces captions / live chat / clipping.
        flags(enabled(id("mega_spaces_extras"), false), true,
                "x_lite_spaces_captions_enabled", "spaces_captions_enabled",
                "broadcast_captions_enabled", "spaces_live_chat_enabled",
                "broadcast_live_chat_enabled", "live_clipping_crop_enabled",
                "video_clipping_composer_entry_enabled",
                "android_video_clipping_live_replay_enabled");
        // M: XChat extras.
        flags(enabled(id("mega_xchat_extras"), false), true,
                "xchat_chat_themes_enabled", "xchat_message_selection_enabled",
                "xchat_message_date_tap_enabled", "xchat_forward_sheet_v2_enabled",
                "xchat_unified_typeahead_enabled", "xchat_ask_grok_enabled",
                "xchat_meet_link_enabled", "xchat_conversation_details_media_tabs_enabled");
        // N: big-picture notifications (needs FCM; conflicts with Disconnect Google).
        flags(enabled(id("mega_big_picture_notifications"), false), true,
                "x_lite_notifications_push_post_media_big_picture_enabled",
                "x_lite_notifications_push_picture_backfill_enabled");
        // O: sports hubs (content may be region gated).
        flags(enabled(id("mega_sports_hubs"), false), true,
                "android_x_lite_f1_hub_enabled", "android_explore_settings_sports_enabled",
                "x_sports_dash_item_enabled", "x_sports_mlb_gameday_enabled",
                "x_sports_nba_game_starters_enabled"); // poll_interval_seconds is integer, not boolean
        // D: highest quality + 4K upload flag.
        flags(enabled(id("mega_video_quality_4k"), false), true,
                "media_upload_xlite_4k_enabled", "video_resolution_1080p");
        // B: seen-post store.
        flags(enabled(id("mega_hide_seen"), false), true,
                "x_android_seen_posts_room_store_enabled");
        // AA: curated flag presets.
        boolean aa = enabled(id("mega_flag_presets"), false);
        flags(aa, true,
                "video_stitch_enabled", "video_stitch_crop_enabled",
                "video_stitch_music_enabled", "video_stitch_music_save_enabled",
                "video_stitch_quick_edit_enabled", "video_stitch_transitions_enabled",
                "video_stitch_voiceover_enabled", "video_stitch_copy_trimmed_clips_enabled",
                "android_cashtags_composer_attachment_enabled",
                "android_cashtags_composer_typeahead_enabled",
                "android_cashtags_open_chart_sheet_enabled",
                "android_cashtags_search_typeahead_enabled",
                "grok_android_native_experience_enabled",
                "grok_android_native_experience_chat_history_enabled",
                "grok_android_native_experience_tray_enabled",
                "grok_android_native_experience_voice_mode_enabled",
                "birdwatch_consumption_enabled", "birdwatch_contribution_enabled",
                "birdwatch_note_request_mobile_enabled",
                "xchat_transcribe_voice_message_enabled",
                "bookmarks_tray_android_enabled");
        // Paywall/upsell hiding is owned by "Hide premium upsell"; AA does
        // not duplicate those flags.

        // X 12.53 scan presets. Every flag name below was verified present
        // in the 12.53.0 dex and unused in piko before; the entry point is
        // X's own code reading the flag, so no new UI hook is needed. All
        // default OFF. Server rollout may already enable some of these, in
        // which case the toggle is a no-op rather than a breakage.
        // Resume playback position + hold-to-speed in the media gallery.
        flags(enabled(id("mega1253_video_resume_speed"), false), true,
                "android_media_playback_resume_position_enabled",
                "android_media_gallery_video_speed_hold_enabled");
        // Alt-text editor entry in the composer / photo editor.
        flags(enabled(id("mega1253_alt_text_compose"), false), true,
                "alt_text_compose_enabled");
        // Native scheduled-post picker fixes (leave prompt, live time).
        // The server still executes the scheduled post.
        flags(enabled(id("mega1253_native_scheduling"), false), true,
                "android_composer_post_scheduling_fixes_enabled",
                "android_composer_post_scheduling_leave_prompt_tray_enabled",
                "android_composer_post_scheduling_picker_live_time_enabled");
        // Playlist UI inside the immersive media player.
        flags(enabled(id("mega1253_immersive_playlist"), false), true,
                "android_immersive_media_player_playlist_enabled",
                "android_immersive_media_player_playlist_tag_enabled");
        // Search content-type filter + smart-pill typeahead filters.
        flags(enabled(id("mega1253_search_type_filter"), false), true,
                "android_search_content_type_filter_enabled",
                "search_features_smart_pills_typeahead_filters_enabled");
        // Home-screen widgets (calls / scores). Scores content may be
        // region gated by the server; the widget host is client-side.
        flags(enabled(id("mega1253_home_widgets"), false), true,
                "android_home_widgets_enabled",
                "android_home_widget_calls_enabled",
                "android_home_widget_scores_enabled");

        // Catalog batch 2026-12-21: RE-verified 12.53 flag presets.
        flags(enabled(id("mega_catalog_captions"), false), true,
                "persistent_video_settings_captions_enabled",
                "persistent_video_settings_auto_advance_enabled",
                "xlite_immersive_tappable_captions_enabled",
                "device_captions_enabled");
        flags(enabled(id("mega_catalog_library"), false), true,
                "android_library_enabled");
        // Articles reader/cache/audio only; native composer is excluded
        // because it may be Premium-gated on the server.
        flags(enabled(id("mega_catalog_articles_reader"), false), true,
                "xlite_articles_native_reader_enabled",
                "xlite_articles_reader_cache_enabled",
                "xlite_articles_audio_enabled",
                "xlite_articles_floating_inline_action_bar_enabled",
                "xlite_articles_composite_article_enabled");
        flags(enabled(id("mega_catalog_mini_profile"), false), true,
                "x_lite_profile_mini_profile_enabled",
                "android_profile_dark_images_edit_enabled",
                "android_profile_dark_images_fetch_enabled",
                "android_profile_dark_images_render_enabled");
        flags(enabled(id("mega_catalog_search_sort"), false), true,
                "search_latest_tab_sort_dropdown_enabled",
                "search_features_focus_in_place_enabled",
                "android_rich_tabs_search_tab_enabled",
                "android_rich_tabs_explore_tab_enabled");
        flags(enabled(id("mega_catalog_lean_lowend"), false), true,
                "low_ram_thread_caps_enabled",
                "x_lite_profile_mini_profile_low_end_morph_enabled");
        flags(enabled(id("mega_catalog_gestures"), false), true,
                "post_swipe_gestures_enabled",
                "custom_post_swipe_gestures_enabled",
                "x_android_navigation_tab_gestures_enabled",
                "x_android_navigation_avatar_swipe_account_switch_enabled");
        flags(enabled(id("mega_catalog_photo_editor_v2"), false), true,
                "android_xlite_photo_editor_v2_enabled",
                "media_upload_video_editor_redesign_enabled",
                "media_upload_video_editor_captions_edit_enabled",
                "media_upload_video_editor_text_enabled",
                "android_composer_quote_post_picker_enabled",
                "composer_save_draft_alert_enabled");
        // Offline Hub cache surface only; Offline Videos quota/Premium
        // gates are not touched.
        flags(enabled(id("mega_catalog_offline_hub"), false), true,
                "android_x_lite_offline_hub_enabled",
                "android_x_lite_offline_hub_trimmed_refresh_enabled");
        flags(enabled(id("mega_catalog_glass_nav"), false), true,
                "android_x_lite_glass_bottom_nav_enabled",
                "android_x_lite_glass_floating_app_bar_enabled",
                "android_x_lite_persistent_bottom_nav_dm_enabled");
    }

    /**
     * Install mega interceptors on every OkHttp client, always BEFORE the
     * Swiss relay interceptor if it is already installed: the relay rewrite
     * must stay the last application interceptor (after X auth), and the
     * mega privacy kill-switch must see the relayed host, not block it.
     */
    public static void configureOkHttpBuilder(OkHttpClient.Builder builder) {
        if (builder == null) return;
        try {
            List<Interceptor> application = builder.interceptors();
            if (application == null) return;
            addOnceBeforeRelay(application, MegaPrivacy.INTERCEPTOR);
            // Hemat Kuota before media capture (capture then sees the
            // already-shrunk URLs) and always before the relay, which stays
            // the last application interceptor after X auth.
            addOnceBeforeRelay(application, MegaQuota.INTERCEPTOR);
            addOnceBeforeRelay(application, MegaMedia.INTERCEPTOR);
            addOnceBeforeRelay(application, MegaLocal.INTERCEPTOR);
            addOnceBeforeRelay(application, MegaExtra.INTERCEPTOR);
        } catch (Throwable ignored) { }
    }

    private static void addOnceBeforeRelay(List<Interceptor> list, Interceptor interceptor) {
        for (Interceptor existing : list) {
            if (existing == interceptor) return;
        }
        int relayIndex = -1;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) instanceof app.morphe.extension.newx.swissprofile.SwissRelayAllHostsInterceptor) {
                relayIndex = i;
                break;
            }
        }
        if (relayIndex >= 0) {
            list.add(relayIndex, interceptor);
        } else {
            list.add(interceptor);
        }
    }
}
