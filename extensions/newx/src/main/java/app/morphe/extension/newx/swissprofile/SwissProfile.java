package app.morphe.extension.newx.swissprofile;

import android.content.res.Configuration;
import android.location.Address;
import android.location.Location;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.LocaleList;
import android.os.SystemClock;
import android.telephony.SubscriptionInfo;
import android.telephony.TelephonyManager;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;

/**
 * Swiss device profile for X: every framework call the "Swiss profile" patch
 * redirects lands here and answers as if the phone were a Swisscom device in
 * Zurich. Method signatures mirror the original calls with the receiver as
 * the first argument, so the patch can swap invoke-virtual for invoke-static
 * in place.
 */
public final class SwissProfile {
    private SwissProfile() { }

    public static final String PROTON_RELAY_SETTING_ID = "newx.advanced.swiss_proton_relay_v2";
    public static final String RELAY_ALL_HOSTS_SETTING_ID = "newx.advanced.swiss_relay_all_hosts";
    public static final String RELAY_PROTON_MODE_SETTING_ID = "newx.advanced.swiss_relay_proton_mode_v2";

    private static final String COUNTRY_ISO = "ch";
    private static final String OPERATOR_NUMERIC = "22801"; // MCC 228 + MNC 01 (Swisscom)
    private static final String OPERATOR_NAME = "Swisscom";
    private static final int SWISSCOM_CARRIER_ID = 16; // AOSP carrier_list.textpb canonical_id for 22801
    private static final String SWISSCOM_ICCID = "8941010000000000000";
    private static final String TIMEZONE_ID = "Europe/Zurich";
    private static final double LATITUDE = 47.3769;   // Zurich
    private static final double LONGITUDE = 8.5417;
    private static final float ACCURACY = 10f;

    /** Called from Application.onCreate() to lock process-local defaults to Zurich / de-CH. */
    public static void init() {
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(TIMEZONE_ID));
            Locale.setDefault(new Locale("de", "CH"));
            LocaleList.setDefault(LocaleList.forLanguageTags("de-CH"));
        } catch (Throwable ignored) {
        }
    }

    public static boolean isProtonRelayEnabled() {
        // Legacy id PROTON_RELAY_SETTING_ID is no longer registered in UI;
        // follow the active Proton mode toggle so behavior matches Settings.
        return isWorkerProtonModeEnabled();
    }

    /**
     * Relay every X host (login included) through the Swiss relay. Defaults to
     * true under its own setting id so a stored false for the older
     * proton-only toggle cannot silently disable it.
     */
    public static boolean isRelayAllHostsEnabled() {
        try {
            return SettingsRegistry.getBooleanOrDefault(RELAY_ALL_HOSTS_SETTING_ID, true);
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    /**
     * Relay egress mode toggle: OFF (default) = Worker murni
     * (Cloudflare Worker direct egress, no Proton),
     * ON = Worker + Proton Swiss (explicit opt-in only).
     * All X hosts stay relayed in both modes; only the egress changes.
     */
    public static boolean isWorkerProtonModeEnabled() {
        try {
            return SettingsRegistry.getBooleanOrDefault(RELAY_PROTON_MODE_SETTING_ID, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** X-Relay-Mode header value for the selected relay egress mode. */
    public static String relayModeHeader() {
        return isWorkerProtonModeEnabled() ? "proton" : "direct";
    }

    public static void configureOkHttpBuilder(OkHttpClient.Builder builder) {
        if (builder == null) return;
        try {
            List<Interceptor> application = builder.interceptors();
            if (application != null) {
                // Relay MUST be the last application interceptor. X's own
                // auth interceptor only adds Authorization/CSRF/cookies for
                // *.x.com hosts; rewriting the host to the relay before it
                // runs sends anonymous requests and X replies 400 code 215
                // "Bad Authentication data" (proven live 2026-12-21 in both
                // direct and Proton modes). Appended after every app
                // interceptor, auth is already on the request when the host
                // is rewritten. Remove-then-append also re-asserts last
                // position if another configure hook ran first.
                application.remove(SwissRelayAllHostsInterceptor.INSTANCE);
                application.add(SwissRelayAllHostsInterceptor.INSTANCE);
            }

            List<Interceptor> network = builder.networkInterceptors();
            boolean hasNetwork = false;
            if (network != null) {
                for (Interceptor interceptor : network) {
                    if (interceptor instanceof SwissNetworkInterceptor) {
                        hasNetwork = true;
                        break;
                    }
                }
            }
            if (!hasNetwork) {
                builder.addNetworkInterceptor(SwissNetworkInterceptor.INSTANCE);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Patched by the "Swiss profile" patch option. */
    public static String getPhoneNumber() {
        // Q: per-install unique Swiss number instead of one constant for all installs.
        try {
            String unique = app.morphe.extension.newx.mega.MegaPrivacy.uniquePhone();
            if (unique != null && !unique.isEmpty()) return unique;
        } catch (Throwable ignored) { }
        return "+41791234567";
    }

    // TelephonyManager
    public static String getSimCountryIso(TelephonyManager tm) { return COUNTRY_ISO; }
    public static String getSimCountryIso(TelephonyManager tm, int subId) { return COUNTRY_ISO; }
    public static String getNetworkCountryIso(TelephonyManager tm) { return COUNTRY_ISO; }
    public static String getNetworkCountryIso(TelephonyManager tm, int subId) { return COUNTRY_ISO; }
    public static String getSimOperator(TelephonyManager tm) { return OPERATOR_NUMERIC; }
    public static String getSimOperatorName(TelephonyManager tm) { return OPERATOR_NAME; }
    public static String getNetworkOperator(TelephonyManager tm) { return OPERATOR_NUMERIC; }
    public static String getNetworkOperatorName(TelephonyManager tm) { return OPERATOR_NAME; }
    public static String getLine1Number(TelephonyManager tm) { return getPhoneNumber(); }
    public static String getLine1Number(TelephonyManager tm, int subId) { return getPhoneNumber(); }
    public static int getSimCarrierId(TelephonyManager tm) { return SWISSCOM_CARRIER_ID; }
    public static int getSimSpecificCarrierId(TelephonyManager tm) { return SWISSCOM_CARRIER_ID; }
    public static CharSequence getSimCarrierIdName(TelephonyManager tm) { return OPERATOR_NAME; }
    public static CharSequence getSimSpecificCarrierIdName(TelephonyManager tm) { return OPERATOR_NAME; }
    public static boolean isDataRoamingEnabled(TelephonyManager tm) { return false; }

    // SubscriptionInfo
    public static String getCountryIso(SubscriptionInfo info) { return COUNTRY_ISO; }
    public static CharSequence getCarrierName(SubscriptionInfo info) { return OPERATOR_NAME; }
    public static CharSequence getDisplayName(SubscriptionInfo info) { return OPERATOR_NAME; }
    public static String getNumber(SubscriptionInfo info) { return getPhoneNumber(); }
    public static String getMccString(SubscriptionInfo info) { return "228"; }
    public static String getMncString(SubscriptionInfo info) { return "01"; }
    public static int getCarrierId(SubscriptionInfo info) { return SWISSCOM_CARRIER_ID; }
    public static String getIccId(SubscriptionInfo info) {
        try {
            String unique = app.morphe.extension.newx.mega.MegaPrivacy.uniqueIccid();
            if (unique != null && !unique.isEmpty()) return unique;
        } catch (Throwable ignored) { }
        return SWISSCOM_ICCID;
    }
    public static int getDataRoaming(SubscriptionInfo info) { return 0; }

    // Locale / ICU / Configuration (static originals have no receiver)
    public static Locale localeDefault() { return new Locale("de", "CH"); }
    public static Locale localeDefault(Locale.Category category) { return new Locale("de", "CH"); }
    public static android.icu.util.ULocale uLocaleDefault() {
        return android.icu.util.ULocale.forLocale(localeDefault());
    }
    public static LocaleList localeListDefault() {
        return LocaleList.forLanguageTags("de-CH");
    }

    /**
     * Preserves a user-chosen non-Indonesian UI language (e.g. en -> en-CH) while rewriting
     * Indonesian/empty locales to de-CH so device region never leaks as ID.
     */
    public static LocaleList getLocales(Configuration config) {
        if (config == null) return localeListDefault();
        LocaleList raw = config.getLocales();
        if (raw == null || raw.isEmpty()) return localeListDefault();
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        for (int i = 0; i < raw.size(); i++) {
            Locale loc = raw.get(i);
            if (loc == null) continue;
            String lang = loc.getLanguage();
            if (lang == null || lang.isEmpty() || "id".equalsIgnoreCase(lang) || "in".equalsIgnoreCase(lang)) {
                tags.add("de-CH");
            } else {
                tags.add(lang.toLowerCase(Locale.ROOT) + "-CH");
            }
        }
        if (tags.isEmpty()) return localeListDefault();
        return LocaleList.forLanguageTags(String.join(",", tags));
    }

    // TimeZone / ZoneId / Calendar / ICU TimeZone
    public static TimeZone timeZoneDefault() { return TimeZone.getTimeZone(TIMEZONE_ID); }
    public static ZoneId zoneIdDefault() { return ZoneId.of(TIMEZONE_ID); }
    public static android.icu.util.TimeZone icuTimeZoneDefault() {
        return android.icu.util.TimeZone.getTimeZone(TIMEZONE_ID);
    }
    public static Calendar calendarInstance() {
        return Calendar.getInstance(timeZoneDefault(), localeDefault());
    }
    public static Calendar calendarInstance(Locale locale) {
        return Calendar.getInstance(timeZoneDefault(), locale != null ? locale : localeDefault());
    }

    // Location & Address
    public static double getLatitude(Location location) {
        try { return app.morphe.extension.newx.mega.MegaPrivacy.uniqueCoords()[0]; }
        catch (Throwable ignored) { return LATITUDE; }
    }
    public static double getLongitude(Location location) {
        try { return app.morphe.extension.newx.mega.MegaPrivacy.uniqueCoords()[1]; }
        catch (Throwable ignored) { return LONGITUDE; }
    }
    public static float getAccuracy(Location location) { return ACCURACY; }
    public static boolean isFromMockProvider(Location location) { return false; }
    public static boolean isMock(Location location) { return false; }

    public static Location getLastKnownLocation(android.location.LocationManager manager, String provider) {
        Location location = new Location(provider != null ? provider : "gps");
        double lat = LATITUDE;
        double lon = LONGITUDE;
        try {
            double[] coords = app.morphe.extension.newx.mega.MegaPrivacy.uniqueCoords();
            if (coords != null && coords.length == 2) {
                lat = coords[0];
                lon = coords[1];
            }
        } catch (Throwable ignored) { }
        location.setLatitude(lat);
        location.setLongitude(lon);
        location.setAccuracy(ACCURACY);
        location.setTime(System.currentTimeMillis());
        location.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        return location;
    }

    public static String getCountryCode(Address address) { return "CH"; }
    public static String getCountryName(Address address) { return "Switzerland"; }
    public static String getLocality(Address address) { return "Zürich"; }
    public static String getAdminArea(Address address) { return "Zurich"; }
    public static String getPostalCode(Address address) { return "8001"; }

    // Wi-Fi (prevent BSSID/SSID geolocation leak)
    public static String getBSSID(WifiInfo info) { return null; }
    public static String getSSID(WifiInfo info) { return "<unknown ssid>"; }
    public static List<?> getScanResults(WifiManager manager) {
        return new ArrayList<>(Collections.emptyList());
    }
}
