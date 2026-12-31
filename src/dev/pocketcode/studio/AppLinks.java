package dev.pocketcode.studio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;

/**
 * Links in Owlbit's own web views (the agent's browser and the page shown to the user) that belong to a phone app
 * (owner 2026-12-31 20:43: BankID and every app like it; one general rule, no per-app code):
 * <ul>
 * <li>any non-web scheme (bankid:, swish:, tel:, mailto:, market:, whatsapp:, …) opens its app;</li>
 * <li>intent:// links open their app, else their browser_fallback_url loads in the page;</li>
 * <li>an http(s) link the user taps, or a page sends on a tap, opens a non-browser app that claims it (verified
 * app links such as app.bankid.com), else it loads in the page as usual.</li>
 * </ul>
 * When Android does not let Owlbit bring an app to the front (Owlbit not on screen), a notification opens it on tap.
 */
final class AppLinks {
    private AppLinks() {}

    private static final String CHANNEL = "app_links";

    /** For WebViewClient.shouldOverrideUrlLoading: true when the link was handed to an app (or dropped). */
    static boolean override(Context c, WebView v, WebResourceRequest r) {
        if (r == null || !r.isForMainFrame() && !r.hasGesture())
            return false;
        return override(c, v, r.getUrl(), r.hasGesture());
    }

    static boolean override(Context c, WebView v, Uri u, boolean gesture) {
        if (u == null)
            return false;
        String sc = u.getScheme() == null ? "" : u.getScheme().toLowerCase(java.util.Locale.ROOT);
        switch (sc) {
            case "about": case "data": case "blob": case "javascript": case "file":
                return false;
            case "http": case "https":
                if (!gesture || Build.VERSION.SDK_INT < 30)
                    return false;
                Intent web = new Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE)
                                     .addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER);
                return launch(c, web, u.getHost());
            case "intent":
                try {
                    Intent i = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME);
                    i.addCategory(Intent.CATEGORY_BROWSABLE);
                    i.setComponent(null);
                    i.setSelector(null);
                    if (launch(c, i, i.getPackage()))
                        return true;
                    String fallback = i.getStringExtra("browser_fallback_url");
                    if (fallback != null && (fallback.startsWith("https://") || fallback.startsWith("http://")) && v != null)
                        v.post(() -> v.loadUrl(fallback));
                } catch (Exception ignored) {
                }
                return true;
            default:
                if (sc.isEmpty())
                    return true;
                launch(c, new Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE), sc);
                return true; // a web view can't load it either way
        }
    }

    /** Starts the app for {@code i}; false when no app handles it. */
    private static boolean launch(Context c, Intent i, String what) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (c.getPackageManager().resolveActivity(i, 0) == null && Build.VERSION.SDK_INT < 30)
            return false;
        boolean front = MainActivity.visible
                || (Build.VERSION.SDK_INT >= 23 && android.provider.Settings.canDrawOverlays(c));
        if (!front) { // a background start would be dropped silently: let a tap open it
            if (c.getPackageManager().resolveActivity(i, 0) == null)
                return false;
            notifyOpen(c, i);
            return true;
        }
        try {
            c.startActivity(i);
            return true;
        } catch (ActivityNotFoundException e) {
            return false;
        } catch (Exception e) {
            notifyOpen(c, i);
            return true;
        }
    }

    private static void notifyOpen(Context c, Intent i) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null)
                return;
            if (nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Open apps", NotificationManager.IMPORTANCE_HIGH));
            String app = "the app";
            try {
                android.content.pm.ResolveInfo ri = c.getPackageManager().resolveActivity(i, 0);
                if (ri != null)
                    app = String.valueOf(ri.loadLabel(c.getPackageManager()));
            } catch (Exception ignored) {
            }
            PendingIntent pi = PendingIntent.getActivity(c, 7301, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            nm.notify(7301, new Notification.Builder(c, CHANNEL)
                                    .setSmallIcon(PocketService.smallIcon(c))
                                    .setContentTitle("Open " + app)
                                    .setContentText("A page needs you to continue in " + app + ".")
                                    .setContentIntent(pi)
                                    .setAutoCancel(true)
                                    .build());
        } catch (Exception ignored) {
        }
    }
}
