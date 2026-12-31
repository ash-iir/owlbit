package dev.pocketcode.studio;

import android.app.RemoteInput;
import android.content.*;
import android.os.Bundle;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.*;

/**
 * Actions of an automation's result notification (AutomationNotify): Reply queues the typed text as a follow-up
 * prompt into that conversation (FollowUps) and sends it at once when the app is on screen; Snooze 1h re-runs the
 * automation in an hour (AutomationReceiver.runAt); Mute pauses the automation. Each one replaces the notification
 * with a silent status line.
 */
public final class ActionReceiver extends BroadcastReceiver {
    static final String ACTION_REPLY = "app.owlbit.AUTOMATION_REPLY";
    static final String ACTION_SNOOZE = "app.owlbit.AUTOMATION_SNOOZE";
    static final String ACTION_MUTE = "app.owlbit.AUTOMATION_MUTE";
    /** A button on a PhoneTools notification: sends its reply text into that conversation. */
    static final String ACTION_PHONE_REPLY = "app.owlbit.PHONE_REPLY";
    static final long SNOOZE = 60L * 60 * 1000;

    @Override
    public void onReceive(Context c, Intent intent) {
        if (intent == null || intent.getAction() == null)
            return;
        final Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        // RemoteInput results are read here, on the delivering thread, before the intent is handed off
        String typed = null;
        if (ACTION_REPLY.equals(intent.getAction())) {
            Bundle r = RemoteInput.getResultsFromIntent(intent);
            CharSequence cs = r == null ? null : r.getCharSequence(AutomationNotify.KEY_REPLY);
            typed = cs == null ? "" : cs.toString().trim();
        }
        final String reply = typed;
        final Intent in = intent;
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                handle(app, in, reply);
            } catch (Exception ignored) {
            } finally {
                pr.finish();
            }
        }, "automation-action").start();
    }

    private static void handle(Context c, Intent in, String reply) {
        String action = in.getAction();
        if (ACTION_PHONE_REPLY.equals(action)) { // a button on a PhoneTools notification
            String project = nz(in.getStringExtra(AutomationNotify.X_PROJECT));
            String chat = nz(in.getStringExtra(AutomationNotify.X_CHAT));
            String text = nz(in.getStringExtra(PhoneTools.X_TEXT));
            int nid = in.getIntExtra(PhoneTools.X_ID, 0);
            String title = nz(in.getStringExtra(AutomationNotify.X_TITLE));
            if (chat.isEmpty() || text.isEmpty())
                return;
            int how = deliver(c, project, chat, text);
            PhoneTools.replied(c, nid, title, "\u201c" + text + "\u201d",
                    how == SAVED ? "Saved \u00b7 tap to send" : "Sent",
                    how == SENT ? null : AutomationNotify.followUpIntent(c, project, chat));
            return;
        }
        String id = in.getStringExtra(AutomationNotify.X_AUTOMATION);
        if (id == null || id.isEmpty())
            return;
        String project = nz(in.getStringExtra(AutomationNotify.X_PROJECT));
        String chat = nz(in.getStringExtra(AutomationNotify.X_CHAT));
        String title = nz(in.getStringExtra(AutomationNotify.X_TITLE));
        String summary = nz(in.getStringExtra(AutomationNotify.X_SUMMARY));
        if (ACTION_REPLY.equals(action)) {
            if (reply == null || reply.isEmpty() || chat.isEmpty()) {
                AutomationNotify.update(c, id, project, chat, title, summary, "No reply typed", null);
                return;
            }
            int how = deliver(c, project, chat, reply);
            if (how == SENT) {
                AutomationNotify.update(c, id, project, chat, title, summary, "Reply sent", null);
                return;
            }
            AutomationNotify.update(c, id, project, chat, title, summary,
                    how == OPENED ? "Reply sent" : "Reply saved \u00b7 tap to send", AutomationNotify.followUpIntent(c, project, chat));
            return;
        }
        if (ACTION_SNOOZE.equals(action)) {
            long at = System.currentTimeMillis() + SNOOZE;
            AutomationReceiver.runAt(c, id, at);
            String when = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(at));
            AutomationNotify.update(c, id, project, chat, title, summary, "Runs again at " + when, null);
            return;
        }
        if (ACTION_MUTE.equals(action)) {
            JSONObject o = AutomationStore.mutate(c, id, x -> x.put("enabled", false));
            AutomationReceiver.cancel(c, id);
            if (o != null)
                AutomationReceiver.schedule(c, o); // paused: clears its stored next run
            AutomationNotify.update(c, id, project, chat, title, summary, "Paused", null);
        }
    }

    static final int SAVED = 0, OPENED = 1, SENT = 2;

    /**
     * Queues {@code text} as a follow-up prompt into {@code project}/{@code chat} (FollowUps) and sends it: at once
     * when the app is on screen ({@link #SENT}), else by opening the app when it may draw over other apps
     * ({@link #OPENED}); otherwise it waits for a tap on the notification ({@link #SAVED}).
     */
    static int deliver(Context c, String project, String chat, String text) {
        FollowUps.add(c, project, chat, text);
        final MainActivity live = MainActivity.live;
        if (live != null && MainActivity.visible) {
            live.runOnUiThread(() -> live.runFollowUp(project, chat, text));
            return SENT;
        }
        // Android blocks activity starts from a notification's broadcast (trampoline) unless the app may draw
        // over other apps; otherwise the tap on the updated notification opens the app and sends it.
        if (android.provider.Settings.canDrawOverlays(c)) {
            try {
                c.startActivity(new Intent(c, MainActivity.class)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                                                | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                        .putExtra("openProject", project)
                                        .putExtra("openChat", chat)
                                        .putExtra("followUps", true));
                return OPENED;
            } catch (Exception ignored) {
            }
        }
        return SAVED;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
