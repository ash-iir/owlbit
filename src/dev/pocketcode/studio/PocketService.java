package dev.pocketcode.studio;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.*;

/**
 * Foreground service that keeps the app process (and so the OpenCode engine processes it started) alive while a
 * chat response or a Co mode run works in the background. Ongoing notification with live status, a Stop action
 * and tap-to-open; a partial wake lock is held only while work runs. Started when work begins, stopped when idle.
 */
public final class PocketService extends Service {
    static final String CHANNEL = "work", ACTION_STOP = "app.owlbit.STOP";
    /** Runs queued automations without a window (HeadlessRunner), e.g. after an exact alarm on Android 15+. */
    static final String ACTION_RUN = "app.owlbit.RUN_AUTOMATIONS";
    static final int ID = 7;
    static volatile String title = "Owlbit", text = "Working…", openProject = "", openChat = "";
    static volatile Runnable onStop;
    static volatile boolean active;
    /** True between the app window's start() and stop(): a headless runner finishing must not stop its run. */
    static volatile boolean appActive;
    private static long lastUpdate;
    private PowerManager.WakeLock lock;

    static void start(Context c, String t, String x, String project, String chat) {
        title = t;
        text = x;
        openProject = project == null ? "" : project;
        openChat = chat == null ? "" : chat;
        appActive = true;
        active = true;
        try {
            c.startForegroundService(new Intent(c, PocketService.class));
        } catch (Exception ignored) {
            // Not allowed from the background on this device; work still runs while the app is visible.
        }
    }
    static void update(Context c, String t, String x) {
        if (!active)
            return;
        if (t != null)
            title = t;
        if (x != null)
            text = x;
        long now = SystemClock.elapsedRealtime();
        if (now - lastUpdate < 900)
            return;
        lastUpdate = now;
        try {
            ((NotificationManager) c.getSystemService(NOTIFICATION_SERVICE)).notify(ID, build(c));
        } catch (Exception ignored) {
        }
    }
    /** Sets what the notification shows and where a tap opens, right away (several chats running change it). */
    static void set(Context c, String t, String x, String project, String chat) {
        if (!active)
            return;
        title = t;
        text = x;
        openProject = project == null ? "" : project;
        openChat = chat == null ? "" : chat;
        lastUpdate = 0;
        update(c, null, null);
    }
    static void stop(Context c) {
        synchronized (PocketService.class) {
            appActive = false;
            if (HeadlessRunner.active) { // a background automation run still needs the service: show it again
                title = HeadlessRunner.title;
                text = HeadlessRunner.status;
                openProject = HeadlessRunner.runningProject;
                openChat = HeadlessRunner.runningChat;
                lastUpdate = 0;
                update(c, null, null);
                return;
            }
            active = false;
        }
        try {
            c.stopService(new Intent(c, PocketService.class));
        } catch (Exception ignored) {
        }
    }

    /**
     * Starts the service to run queued automations headless (HeadlessRunner). Allowed from the background right after
     * an exact alarm (and while the app is visible); false when Android refused the start.
     */
    static boolean runAutomations(Context c) {
        synchronized (PocketService.class) {
            if (!appActive && !HeadlessRunner.active) {
                title = "Automation";
                text = "Running in the background\u2026";
                openProject = "";
                openChat = "";
            }
            active = true;
        }
        try {
            c.startForegroundService(new Intent(c, PocketService.class).setAction(ACTION_RUN));
            return true;
        } catch (Exception e) { // ForegroundServiceStartNotAllowedException and friends
            synchronized (PocketService.class) {
                if (!appActive && !HeadlessRunner.active)
                    active = false;
            }
            return false;
        }
    }
    /** The headless runner is done: stops the service unless the app window's own run still uses it. */
    static void runnerDone(Context c) {
        synchronized (PocketService.class) {
            if (appActive)
                return;
            active = false;
        }
        try {
            c.stopService(new Intent(c, PocketService.class));
        } catch (Exception ignored) {
        }
    }

    static void channel(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Running tasks", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while the agent works in the background");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }
    static int smallIcon(Context c) {
        int id = c.getResources().getIdentifier("ic_stat_o", "drawable", c.getPackageName());
        return id != 0 ? id : c.getApplicationInfo().icon;
    }
    static PendingIntent openIntent(Context c, String project, String chat) {
        Intent open = new Intent(c, MainActivity.class)
                              // singleTask in the manifest already reuses the one window; CLEAR_TOP also drops a
                              // picker or other screen left above it, so the tap lands on the conversation.
                              .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK
                                      | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                              .putExtra("openProject", project)
                              .putExtra("openChat", chat);
        return PendingIntent.getActivity(c, (project + "/" + chat).hashCode(), open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
    static Notification build(Context c) {
        channel(c);
        PendingIntent stop = PendingIntent.getService(c, 1, new Intent(c, PocketService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
                                         .setSmallIcon(smallIcon(c))
                                         .setColor(0xff2f71e3)
                                         .setContentTitle(title)
                                         .setContentText(NotifyText.line(text))
                                         .setOngoing(true)
                                         .setOnlyAlertOnce(true)
                                         .setShowWhen(false)
                                         .setProgress(0, 0, true)
                                         .setContentIntent(openIntent(c, openProject, openChat))
                                         .addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, "Stop", stop).build());
        if (Build.VERSION.SDK_INT >= 31)
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = build(this);
        try {
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else
                startForeground(ID, n);
        } catch (Exception e) {
            if (intent != null && ACTION_RUN.equals(intent.getAction()))
                HeadlessRunner.couldNotStart(getApplicationContext()); // "Automation due" notification instead
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_RUN.equals(intent.getAction())) {
            acquire();
            HeadlessRunner.start(getApplicationContext());
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            HeadlessRunner.stopRequested();
            Runnable r = onStop;
            if (r != null)
                new Handler(Looper.getMainLooper()).post(r);
            text = "Stopping…";
            update(this, null, "Stopping…");
            return START_NOT_STICKY;
        }
        if (!active) {
            stopSelf();
            return START_NOT_STICKY;
        }
        acquire();
        return START_NOT_STICKY;
    }
    private void acquire() {
        if (lock == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pocket:work");
            lock.setReferenceCounted(false);
            lock.acquire(3 * 60 * 60 * 1000L);
        }
    }
    @Override
    public void onTimeout(int startId, int fgsType) {
        // Android 15+ dataSync cap: a headless automation run in progress is stopped and recorded as failed
        HeadlessRunner.timedOut();
        stopSelf();
    }
    @Override
    public void onDestroy() {
        if (lock != null && lock.isHeld())
            lock.release();
        lock = null;
        super.onDestroy();
    }
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
