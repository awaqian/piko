package app.morphe.extension.newx.xswipe;

import android.media.AudioFocusRequest;
import android.media.AudioManager;

/**
 * "Keep audio playing" (own patch, independent of the swipe, ambient and rotation patches).
 *
 * The patch rewrites every call X's video player makes to AudioManager.requestAudioFocus(...) /
 * abandonAudioFocus(...) so it lands here instead. Nothing is requested from the system:
 *  - other apps (music, YouTube, a call-recorder, MixedAudio...) are never told to stop or duck
 *    when an X video starts playing;
 *  - X never registers a focus listener, so it never receives AUDIOFOCUS_LOSS and its video keeps
 *    playing when another app starts audio.
 * The player is told the request was granted, so it does not pause itself (same idea as setting
 * handleAudioFocus = false in Glass IPTV).
 *
 * The "Keep audio playing" switch (Piko settings > Swipe Patches) turns the bypass off at runtime: the
 * methods then make the real AudioManager calls. The patch skips this class when it rewrites calls,
 * otherwise those real calls would point back here.
 *
 * Plain static methods, no state, never throws into the app.
 */
public final class AudioFocusBypass {
    private AudioFocusBypass() { }

    private static AudioFocusRequest duckRequest;

    private static boolean duck() {
        return SwipeSettings.enabledDefaultOff(SwipeSettings.DUCK);
    }

    /** Legacy: AudioManager.requestAudioFocus(listener, streamType, durationHint). */
    public static int requestAudioFocus(AudioManager am,
                                        AudioManager.OnAudioFocusChangeListener listener,
                                        int streamType, int durationHint) {
        if (duck()) {
            return am.requestAudioFocus(listener, streamType,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
        }
        if (!SwipeSettings.enabled(SwipeSettings.AUDIO)) return am.requestAudioFocus(listener, streamType, durationHint);
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    /** API 26+: AudioManager.requestAudioFocus(AudioFocusRequest). */
    public static int requestAudioFocus(AudioManager am, AudioFocusRequest request) {
        if (duck()) {
            try {
                AudioFocusRequest.Builder builder = new AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
                if (request.getAudioAttributes() != null) {
                    builder.setAudioAttributes(request.getAudioAttributes());
                }
                // No public listener getter on AudioFocusRequest; carry it
                // over reflectively when present, duck without it otherwise.
                try {
                    java.lang.reflect.Field field = AudioFocusRequest.class
                            .getDeclaredField("mOnAudioFocusChangeListener");
                    field.setAccessible(true);
                    Object listener = field.get(request);
                    if (listener instanceof AudioManager.OnAudioFocusChangeListener) {
                        builder.setOnAudioFocusChangeListener(
                                (AudioManager.OnAudioFocusChangeListener) listener);
                    }
                } catch (ReflectiveOperationException | RuntimeException ignored) { }
                builder.setWillPauseWhenDucked(request.willPauseWhenDucked());
                duckRequest = builder.build();
                return am.requestAudioFocus(duckRequest);
            } catch (RuntimeException ignored) {
                return am.requestAudioFocus(request);
            }
        }
        if (!SwipeSettings.enabled(SwipeSettings.AUDIO)) return am.requestAudioFocus(request);
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    /** Legacy: AudioManager.abandonAudioFocus(listener). Nothing was requested, so nothing to give back. */
    public static int abandonAudioFocus(AudioManager am,
                                        AudioManager.OnAudioFocusChangeListener listener) {
        if (duck()) return am.abandonAudioFocus(listener);
        if (!SwipeSettings.enabled(SwipeSettings.AUDIO)) return am.abandonAudioFocus(listener);
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    /** API 26+: AudioManager.abandonAudioFocusRequest(AudioFocusRequest). */
    public static int abandonAudioFocusRequest(AudioManager am, AudioFocusRequest request) {
        if (duck() && duckRequest != null) {
            int result = am.abandonAudioFocusRequest(duckRequest);
            duckRequest = null;
            return result;
        }
        if (!SwipeSettings.enabled(SwipeSettings.AUDIO)) return am.abandonAudioFocusRequest(request);
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }
}
