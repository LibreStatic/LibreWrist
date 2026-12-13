package shminterop.shmbridge.common;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Bundle;

import java.util.Collection;
import java.util.Map;

/**
 * Android glue of the association data: {@link AssociationStore.KV} on private SharedPreferences
 * ({@code secure}, written with commit()), the one store per process, and small helpers.
 */
public final class AndroidPrefs implements AssociationStore.KV {

    static final String PREFS = "secure";
    private static volatile AssociationStore store;

    private final SharedPreferences sp;

    private AndroidPrefs(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The process-wide store; the legacy mode is decided at its first use (see {@link AssociationStore#initMode}). */
    public static AssociationStore store(Context ctx) {
        AssociationStore s = store;
        if (s == null) {
            synchronized (AndroidPrefs.class) {
                s = store;
                if (s == null) {
                    s = new AssociationStore(new AndroidPrefs(ctx));
                    s.initMode(isUpgradedInstall(ctx));
                    store = s;
                }
            }
        }
        return s;
    }

    /** True when this install was updated at least once (so it ran a build before this one). */
    static boolean isUpgradedInstall(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.firstInstallTime != pi.lastUpdateTime;
        } catch (Exception e) {
            return false;
        }
    }

    /** Provisioning result as a Bundle of strings (what {@code content call} prints). */
    public static Bundle toBundle(Map<String, String> r) {
        Bundle b = new Bundle();
        for (Map.Entry<String, String> e : r.entrySet()) b.putString(e.getKey(), e.getValue());
        return b;
    }

    @Override public String get(String key) { return sp.getString(key, null); }

    @Override public boolean commit(Map<String, String> put, Collection<String> remove) {
        SharedPreferences.Editor e = sp.edit();
        for (String k : remove) e.remove(k);
        for (Map.Entry<String, String> en : put.entrySet()) e.putString(en.getKey(), en.getValue());
        return e.commit();
    }
}
