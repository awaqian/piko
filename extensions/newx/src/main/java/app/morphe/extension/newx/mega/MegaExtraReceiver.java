/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import app.morphe.extension.shared.Utils;

/**
 * Ghost-compose alarm + notification actions (Advanced orders 870/871).
 * Declared in the manifest by MegaPatch with exported=false; only our own
 * PendingIntents reach it. It never sends a post: the alarm only posts a
 * "draft siap kirim" notification whose tap opens a prefilled composer.
 */
public final class MegaExtraReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (intent == null) return;
            String draftId = intent.getStringExtra(MegaExtra.EXTRA_GHOST_DRAFT_ID);
            if (draftId == null) return;
            String action = intent.getStringExtra("mega_extra_ghost_action");
            MegaLocal.ScheduledDraft draft = MegaExtra.ghostDraftById(draftId);
            if (MegaExtra.GHOST_ACTION_COPY.equals(action)) {
                if (draft != null) {
                    MegaExtra.copyToClipboard(context, draft.text);
                    Utils.showToastShort("Teks draft disalin");
                }
                return;
            }
            if (MegaExtra.GHOST_ACTION_DELETE.equals(action)) {
                MegaLocal.deleteScheduledDraft(draftId);
                MegaExtra.cancelGhostNotification(draftId);
                Utils.showToastShort("Draft dihapus");
                return;
            }
            // Alarm fired.
            if (!MegaExtra.enabled(MegaExtra.SETTING_GHOST)) return;
            if (draft == null) return;
            MegaExtra.markGhostNotified(draftId);
            MegaExtra.showGhostNotification(draft);
        } catch (Throwable ignored) { }
    }
}
