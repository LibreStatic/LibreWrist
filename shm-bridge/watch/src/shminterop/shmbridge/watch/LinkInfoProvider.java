package shminterop.shmbridge.watch;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

import java.util.Map;

import shminterop.shmbridge.common.AndroidIdentity;
import shminterop.shmbridge.common.AndroidPrefs;
import shminterop.shmbridge.common.AssociationStore;
import shminterop.shmbridge.common.LinkPolicy;
import shminterop.shmbridge.common.LinkStatus;
import shminterop.shmbridge.common.PeerKeys;
import shminterop.shmbridge.common.Provisioning;

/**
 * Link facts and provisioning for the installer, which uses them over adb:
 * {@code adb shell content query --uri content://shminterop.shmbridge.watch.link} and
 * {@code adb shell content call --uri content://shminterop.shmbridge.watch.link --method associate --arg <phone key>}.
 *
 * <p>{@code phone_mac} is the Bluetooth address of the phone that served the last bridge session
 * (on a secure link: only after the phone proved its pinned key); the installer associates it in
 * the Companion Device Manager ({@link CompanionLink}). {@code companion} is 1 when the link runs
 * in companion mode. The protocol 2 columns are described in {@link LinkStatus}.</p>
 *
 * <p>{@link #call} answers {@link Provisioning}'s {@code associate} (arg: the phone bridge's key,
 * base64url), {@code revoke} and {@code identity}. Only the shell, root and the app itself may
 * query or call. The query's only side effect is creating the identity key on first use.</p>
 */
public class LinkInfoProvider extends ContentProvider {

    /** {@code status} (free text) comes last, so nothing in it can pass for a later column. */
    static final String[] COLUMNS = {"phone_mac", "companion",
            "proto", "link_proto", "auth", "update", "peer_app", "id_spki", "id_fp", "peer_fp", "transport",
            "status"};

    @Override public boolean onCreate() { return true; }

    private static void checkCaller() {
        int uid = Binder.getCallingUid();
        if (uid != Process.SHELL_UID && uid != Process.ROOT_UID && uid != Process.myUid()) {
            throw new SecurityException("bridge link info: caller not allowed");
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        checkCaller();
        AssociationStore store = AndroidPrefs.store(getContext());
        LinkStatus ls = RfcommLink.LINK;
        byte[] own = AndroidIdentity.spkiOrNull(LinkPolicy.ROLE_WATCH);
        MatrixCursor c = new MatrixCursor(COLUMNS, 1);
        c.addRow(new Object[] {
                RfcommLink.phoneMac(getContext()),
                RfcommLink.companion ? 1 : 0,
                LinkStatus.PROTO,
                ls.linkProto(),
                ls.auth(store.state()),
                ls.update(),
                ls.peerApp(),
                own == null ? "" : PeerKeys.encode(own),
                own == null ? "" : PeerKeys.fingerprint(own),
                store.peerFp(),
                ls.transport(),
                LinkStatus.plainText(RfcommLink.status)});
        return c;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        checkCaller();
        AssociationStore store = AndroidPrefs.store(getContext());
        byte[] own = AndroidIdentity.spkiOrNull(LinkPolicy.ROLE_WATCH);
        Map<String, String> r = Provisioning.handle(method, arg, store, own);
        Log.i(BridgeHub.TAG, "provisioning: " + method + " -> " + (Boolean.parseBoolean(r.get("ok"))
                ? "ok" + (r.containsKey("peer_fp") ? " peer " + PeerKeys.shortFp(r.get("peer_fp")) : "")
                : "failed (" + r.get("error") + ")"));
        if ("true".equals(r.get("changed"))) {
            RfcommLink.LINK.associationChanged();
            RfcommLink.onAssociationChanged(getContext());
        }
        return AndroidPrefs.toBundle(r);
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("read-only"); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException("read-only"); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException("read-only"); }
}
