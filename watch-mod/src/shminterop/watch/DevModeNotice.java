package shminterop.watch;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import java.util.Locale;

/**
 * Tells the user on the watch that Health Platform developer mode is off, when a measurement that
 * needs the Health Tracking service (ECG, BP) is refused with SDK_POLICY_ERROR. Without it the
 * refusal only shows as a measurement that never sees the finger or that times out (#83). A short
 * toast over the measurement screen, at most once every {@link #MIN_INTERVAL_MS}; not used by
 * background trackers (SpO2, IHRN), which would show it at night.
 *
 * The text is in this class, not in resources: our code is injected into the vendor app, which has
 * no resources of ours. Non-ASCII characters are written as escapes (the dex build reads the source
 * in the platform encoding).
 */
public final class DevModeNotice {

    static final String TAG = "DevModeNotice";
    static final long MIN_INTERVAL_MS = 30_000L;

    private static final Object LOCK = new Object();
    private static boolean shown;
    private static long lastShownMs;

    private DevModeNotice() {}

    /** Shows the notice for [source] (for the log) unless one was shown less than {@link #MIN_INTERVAL_MS} ago. */
    public static void show(final Context ctx, String source) {
        if (ctx == null) {
            Log.i(TAG, source + " refused by the Health Tracking service; no context for the notice");
            return;
        }
        if (!claim(SystemClock.elapsedRealtime())) return;
        Log.i(TAG, source + " refused by the Health Tracking service: showing the developer mode notice");
        final String text = text(Locale.getDefault());
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    try {
                        Toast.makeText(ctx, text, Toast.LENGTH_LONG).show();
                    } catch (Throwable t) {
                        Log.w(TAG, "toast failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "toast post failed: " + t);
        }
    }

    /** Whether a notice may be shown at [nowMs], recording it if so. */
    static boolean claim(long nowMs) {
        synchronized (LOCK) {
            if (shown && nowMs - lastShownMs < MIN_INTERVAL_MS) return false;
            shown = true;
            lastShownMs = nowMs;
            return true;
        }
    }

    /** Forgets the last notice (host tests). */
    static void reset() {
        synchronized (LOCK) { shown = false; }
    }

    /** The notice in the watch's language, in the patcher's languages; English otherwise. */
    static String text(Locale locale) {
        String lang = locale == null ? "" : locale.getLanguage();
        if ("id".equals(lang)) lang = "in";
        if ("zh".equals(lang)) {
            String country = locale.getCountry();
            boolean traditional = "Hant".equals(locale.getScript())
                    || "TW".equals(country) || "HK".equals(country) || "MO".equals(country);
            return traditional
                    ? "Health Platform \u958b\u767c\u4eba\u54e1\u6a21\u5f0f\u5df2\u95dc\u9589\u3002\u8acb\u7528 LibreWrist \u958b\u555f\u3002"
                    : "Health Platform \u5f00\u53d1\u8005\u6a21\u5f0f\u5df2\u5173\u95ed\u3002\u8bf7\u7528 LibreWrist \u5f00\u542f\u3002";
        }
        switch (lang) {
            case "ar": return "\u0648\u0636\u0639 \u0627\u0644\u0645\u0637\u0648\u0631 \u0641\u064a Health Platform \u0645\u062a\u0648\u0642\u0641. \u0634\u063a\u0651\u0644\u0647 \u0628\u0627\u0633\u062a\u062e\u062f\u0627\u0645 LibreWrist.";
            case "cs": return "Re\u017eim v\u00fdvoj\u00e1\u0159e Health Platform je vypnut\u00fd. Zapn\u011bte ho v LibreWrist.";
            case "de": return "Der Entwicklermodus von Health Platform ist aus. Schalte ihn mit LibreWrist ein.";
            case "es": return "El modo desarrollador de Health Platform est\u00e1 desactivado. Act\u00edvalo con LibreWrist.";
            case "fr": return "Le mode d\u00e9veloppeur de Health Platform est d\u00e9sactiv\u00e9. Activez-le avec LibreWrist.";
            case "hi": return "Health Platform \u0915\u093e \u0921\u0947\u0935\u0932\u092a\u0930 \u092e\u094b\u0921 \u092c\u0902\u0926 \u0939\u0948\u0964 \u0907\u0938\u0947 LibreWrist \u0938\u0947 \u091a\u093e\u0932\u0942 \u0915\u0930\u0947\u0902\u0964";
            case "in": return "Mode pengembang Health Platform nonaktif. Aktifkan dengan LibreWrist.";
            case "it": return "La modalit\u00e0 sviluppatore di Health Platform \u00e8 disattivata. Attivala con LibreWrist.";
            case "ja": return "Health Platform \u306e\u958b\u767a\u8005\u30e2\u30fc\u30c9\u304c\u30aa\u30d5\u3067\u3059\u3002LibreWrist \u3067\u30aa\u30f3\u306b\u3057\u3066\u304f\u3060\u3055\u3044\u3002";
            case "ko": return "Health Platform \uac1c\ubc1c\uc790 \ubaa8\ub4dc\uac00 \uaebc\uc838 \uc788\uc2b5\ub2c8\ub2e4. LibreWrist\uc5d0\uc11c \ucf1c\uc138\uc694.";
            case "nl": return "De ontwikkelaarsmodus van Health Platform staat uit. Zet hem aan met LibreWrist.";
            case "pl": return "Tryb programisty Health Platform jest wy\u0142\u0105czony. W\u0142\u0105cz go w LibreWrist.";
            case "pt": return "O modo de desenvolvedor do Health Platform est\u00e1 desativado. Ative-o com o LibreWrist.";
            case "ru": return "\u0420\u0435\u0436\u0438\u043c \u0440\u0430\u0437\u0440\u0430\u0431\u043e\u0442\u0447\u0438\u043a\u0430 Health Platform \u0432\u044b\u043a\u043b\u044e\u0447\u0435\u043d. \u0412\u043a\u043b\u044e\u0447\u0438\u0442\u0435 \u0435\u0433\u043e \u0432 LibreWrist.";
            case "tr": return "Health Platform geli\u015ftirici modu kapal\u0131. LibreWrist ile a\u00e7\u0131n.";
            case "uk": return "\u0420\u0435\u0436\u0438\u043c \u0440\u043e\u0437\u0440\u043e\u0431\u043d\u0438\u043a\u0430 Health Platform \u0432\u0438\u043c\u043a\u043d\u0435\u043d\u043e. \u0423\u0432\u0456\u043c\u043a\u043d\u0456\u0442\u044c \u0439\u043e\u0433\u043e \u0432 LibreWrist.";
            default: return "Health Platform developer mode is off. Turn it on with LibreWrist.";
        }
    }
}
