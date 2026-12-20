package android.widget;

import android.content.Context;

/** Host-test double of the framework Toast (run-tests.sh only, never dexed): records what was shown. */
public class Toast {
    public static final int LENGTH_LONG = 1;
    public static volatile CharSequence lastShown;
    public static volatile int shownCount;

    private final CharSequence text;

    private Toast(CharSequence text) {
        this.text = text;
    }

    public static Toast makeText(Context context, CharSequence text, int duration) {
        return new Toast(text);
    }

    public void show() {
        lastShown = text;
        shownCount++;
    }
}
