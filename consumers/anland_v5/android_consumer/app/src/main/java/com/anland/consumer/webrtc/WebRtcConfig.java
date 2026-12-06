package com.anland.consumer.webrtc;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * Persisted knobs for the WebRTC exporter, in the app's one settings file.
 *
 * <p>Deliberately not a Settings UI model: the UI in {@code SettingsActivity}
 * reads and writes these keys directly, the way every other section does, so
 * this class only has to own the defaults and the token.</p>
 */
public final class WebRtcConfig {
    /** Same file the rest of the app uses; the keys are prefixed instead. */
    private static final String PREFS = "anland_settings";

    public static final String KEY_ENABLED = "webrtc_enabled";
    public static final String KEY_PORT = "webrtc_port";
    public static final String KEY_TOKEN = "webrtc_token";
    public static final String KEY_BITRATE = "webrtc_bitrate_kbps";
    public static final String KEY_FPS = "webrtc_fps";

    /** A wildcard port; chosen to sit outside the ranges the app already uses. */
    public static final int DEFAULT_PORT = 8090;
    /** 8 Mbit/s is a 1080p desktop at 30 fps with desktop content in it. */
    public static final int DEFAULT_BITRATE_KBPS = 8000;
    /** 30, not the panel's 60: a desktop is mostly static, and at 60 the encoder
     * competes with the compositor for the same GPU -- the result is stutter on
     * both sides rather than a smoother stream. Users can raise it in settings. */
    public static final int DEFAULT_FPS = 30;
    /** Above this the encoder starts to matter more than the link; clamp there. */
    public static final int MAX_BITRATE_KBPS = 50000;

    private WebRtcConfig() {
    }

    public static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean enabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static int port(Context context) {
        int port = prefs(context).getInt(KEY_PORT, DEFAULT_PORT);
        return port >= 1024 && port <= 65535 ? port : DEFAULT_PORT;
    }

    public static int bitrateKbps(Context context) {
        int kbps = prefs(context).getInt(KEY_BITRATE, DEFAULT_BITRATE_KBPS);
        if (kbps < 500) kbps = 500;
        return Math.min(kbps, MAX_BITRATE_KBPS);
    }

    public static int fps(Context context) {
        int fps = prefs(context).getInt(KEY_FPS, DEFAULT_FPS);
        return fps >= 5 && fps <= 120 ? fps : DEFAULT_FPS;
    }

    /**
     * The shared secret the viewer link carries, generated once and kept.
     *
     * <p>Not a substitute for DTLS -- that already encrypts the stream -- but
     * the signalling endpoint is a plain HTTP port on the LAN, and without a
     * token anyone who finds it could watch the desktop. Token in the URL is
     * the same shape DroidVM's crosvm endpoint uses.</p>
     */
    public static String token(Context context) {
        SharedPreferences p = prefs(context);
        String token = p.getString(KEY_TOKEN, null);
        if (token != null && token.length() >= 8)
            return token;
        token = randomToken();
        p.edit().putString(KEY_TOKEN, token).apply();
        return token;
    }

    public static void regenerateToken(Context context) {
        prefs(context).edit().putString(KEY_TOKEN, randomToken()).apply();
    }

    /** Lower-case hex, 16 chars: short enough to type, long enough to not guess. */
    private static String randomToken() {
        byte[] raw = new byte[8];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(raw.length * 2);
        for (byte b : raw)
            sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }
}
