package app.morphe.extension.newx.mega;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

/**
 * Notification actions for the E undo delay: "Batalkan post" stops a post
 * still held by {@link MegaLocal}'s interceptor before it reaches the
 * server, "Kirim sekarang" releases it immediately. Declared in the
 * manifest (exported=false) by MegaPatch, following the
 * NewXCrashCopyReceiver pattern; intents are explicit and carry only the
 * pending-send id.
 */
public final class MegaUndoCancelReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        long id = intent.getLongExtra(MegaLocal.EXTRA_UNDO_ID, -1L);
        String action = intent.getStringExtra(MegaLocal.EXTRA_UNDO_ACTION);
        if (id < 0L || action == null) return;
        try {
            if (MegaLocal.UNDO_ACTION_CANCEL.equals(action)) {
                boolean cancelled = MegaLocal.cancelPendingPost(id);
                Toast.makeText(context,
                        cancelled ? "Post dibatalkan, tidak terkirim"
                                : "Post sudah terkirim, tidak bisa dibatalkan",
                        Toast.LENGTH_SHORT).show();
            } else if (MegaLocal.UNDO_ACTION_SEND_NOW.equals(action)) {
                MegaLocal.sendPendingPostNow(id);
            }
        } catch (Throwable ignored) { }
    }
}
