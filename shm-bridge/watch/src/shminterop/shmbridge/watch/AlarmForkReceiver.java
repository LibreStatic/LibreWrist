package shminterop.shmbridge.watch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Receives the user's actions from the fork of Samsung's Alarm app
 * ({@code /w_alarm/dismiss}, {@code /w_alarm/snooze}) and its failed starts
 * ({@code /w_alarm/failed}). Protected with the signature permission
 * {@code shminterop.shmbridge.permission.ALARM_LINK}: only the fork (same signature)
 * can send.
 */
public class AlarmForkReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String path = intent.getStringExtra("path");
        String data = intent.getStringExtra("data");
        // 0 from an older fork, which names no alert.
        long alert = intent.getLongExtra(AlarmFork.EXTRA_ALERT, 0);
        if ("/w_alarm/failed".equals(path)) {
            AlarmFork.startFailed(context.getApplicationContext(), intent.getLongExtra(AlarmFork.EXTRA_START, 0));
        } else if (path != null) {
            AlarmFork.onForkAction(context.getApplicationContext(), path, data, alert);
        }
    }
}
