package shminterop.watch;

import android.content.Context;
import android.widget.Toast;

import java.util.Locale;

/** Host tests for DevModeNotice: the rate limit, the language choice and the toast itself. */
public final class DevModeNoticeTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
    }

    public static void main(String[] args) {
        DevModeNotice.reset();
        check(DevModeNotice.claim(1_000L), "first notice is shown");
        check(!DevModeNotice.claim(1_000L + DevModeNotice.MIN_INTERVAL_MS - 1), "a second one inside the interval is not");
        check(DevModeNotice.claim(1_000L + DevModeNotice.MIN_INTERVAL_MS), "one after the interval is");

        String en = DevModeNotice.text(Locale.ENGLISH);
        check(en.contains("developer mode") && en.contains("LibreWrist"), "English text");
        check(en.equals(DevModeNotice.text(new Locale("xx"))), "unknown language falls back to English");
        check(en.equals(DevModeNotice.text(null)), "no locale falls back to English");
        check(DevModeNotice.text(Locale.GERMANY).startsWith("Der Entwicklermodus"), "German text");
        check(DevModeNotice.text(new Locale("es", "AR")).startsWith("El modo desarrollador"), "Spanish text for es-AR");
        check(DevModeNotice.text(new Locale("id")).equals(DevModeNotice.text(new Locale("in"))), "id and in are both Indonesian");
        check(!DevModeNotice.text(Locale.SIMPLIFIED_CHINESE).equals(DevModeNotice.text(Locale.TRADITIONAL_CHINESE)),
                "zh-CN and zh-TW differ");
        check(DevModeNotice.text(Locale.forLanguageTag("zh-Hant-US")).equals(DevModeNotice.text(Locale.TRADITIONAL_CHINESE)),
                "the Hant script picks traditional Chinese");
        for (String tag : new String[] {"ar", "cs", "de", "es", "fr", "hi", "in", "it", "ja", "ko", "nl", "pl", "pt", "ru", "tr", "uk", "zh"}) {
            String t = DevModeNotice.text(new Locale(tag));
            check(!t.equals(en) && t.contains("Health Platform") && t.contains("LibreWrist"), "translated text for " + tag);
        }

        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(Locale.ENGLISH);
            DevModeNotice.reset();
            int before = Toast.shownCount;
            DevModeNotice.show(new Context(), "test");
            check(Toast.shownCount == before + 1 && en.contentEquals(Toast.lastShown), "show() posts the toast");
            DevModeNotice.show(new Context(), "test");
            check(Toast.shownCount == before + 1, "show() respects the interval");
            DevModeNotice.reset();
            DevModeNotice.show(null, "test");
            check(Toast.shownCount == before + 1, "no context, no toast");
            DevModeNotice.show(new Context(), "test");
            check(Toast.shownCount == before + 2, "a missing context does not use up the interval");
        } finally {
            Locale.setDefault(saved);
        }

        if (failures > 0) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("DevModeNoticeTest OK");
    }
}
