package app.morphe.extension.newx.swissprofile;

import android.location.Location;
import android.telephony.SubscriptionInfo;
import android.telephony.TelephonyManager;

import java.util.Locale;
import java.util.TimeZone;

/**
 * Swiss device profile for X: every framework call the "Swiss profile" patch
 * redirects lands here and answers as if the phone were a Swisscom device in
 * Zurich. Method signatures mirror the original calls with the receiver as
 * the first argument, so the patch can swap invoke-virtual for invoke-static
 * in place.
 *
 * Inspired by the PrivacyMask LSPosed module's Switzerland profile
 * (MCC 228, Swisscom, Europe/Zurich), reimplemented for Morphe so no
 * LSPosed/LSPatch is needed.
 */
public final class SwissProfile {
    private SwissProfile() { }

    private static final String COUNTRY_ISO = "ch";
    private static final String OPERATOR_NUMERIC = "22801"; // MCC 228 + MNC 01 (Swisscom)
    private static final String OPERATOR_NAME = "Swisscom";
    private static final double LATITUDE = 47.3769;   // Zurich
    private static final double LONGITUDE = 8.5417;
    private static final float ACCURACY = 10f;

    /** Patched by the "Swiss profile" patch option. */
    public static String getPhoneNumber() {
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

    // SubscriptionInfo
    public static String getCountryIso(SubscriptionInfo info) { return COUNTRY_ISO; }
    public static CharSequence getCarrierName(SubscriptionInfo info) { return OPERATOR_NAME; }
    public static CharSequence getDisplayName(SubscriptionInfo info) { return OPERATOR_NAME; }
    public static String getNumber(SubscriptionInfo info) { return getPhoneNumber(); }
    public static String getMccString(SubscriptionInfo info) { return "228"; }
    public static String getMncString(SubscriptionInfo info) { return "01"; }

    // Locale / TimeZone (static originals, no receiver)
    public static Locale localeDefault() { return new Locale("de", "CH"); }
    public static Locale localeDefault(Locale.Category category) { return new Locale("de", "CH"); }
    public static TimeZone timeZoneDefault() { return TimeZone.getTimeZone("Europe/Zurich"); }

    // Location
    public static double getLatitude(Location location) { return LATITUDE; }
    public static double getLongitude(Location location) { return LONGITUDE; }
    public static float getAccuracy(Location location) { return ACCURACY; }

    public static Location getLastKnownLocation(android.location.LocationManager manager, String provider) {
        Location location = new Location(provider != null ? provider : "gps");
        location.setLatitude(LATITUDE);
        location.setLongitude(LONGITUDE);
        location.setAccuracy(ACCURACY);
        location.setTime(System.currentTimeMillis());
        location.setElapsedRealtimeNanos(android.os.SystemClock.elapsedRealtimeNanos());
        return location;
    }
}
