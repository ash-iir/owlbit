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
            FollowUps.add(c, project, chat, reply);
            final MainActivity live = MainActivity.live;
            if (live != null && MainActivity.visible) {
                live.runOnUiThread(() -> live.runFollowUp(project, chat, reply));
                AutomationNotify.update(c, id, project, chat, title, summary, "Reply sent", null);
                return;
            }
            // Android blocks activity starts from a notification's broadcast (trampoline) unless the app may draw
            // over other apps; otherwise the tap on the updated notification opens the app and sends it.
            boolean opened = false;
            if (android.provider.Settings.canDrawOverlays(c)) {
                try {
                    c.startActivity(new Intent(c, MainActivity.class)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                                                    | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                            .putExtra("openProject", project)
                                            .putExtra("openChat", chat)
                                            .putExtra("followUps", true));
                    opened = true;
                } catch (Exception ignored) {
                }
            }
            AutomationNotify.update(c, id, project, chat, title, summary,
                    opened ? "Reply sent" : "Reply saved \u00b7 tap to send", AutomationNotify.followUpIntent(c, project, chat));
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

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
