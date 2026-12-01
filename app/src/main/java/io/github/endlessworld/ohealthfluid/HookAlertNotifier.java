package io.github.endlessworld.ohealthfluid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hook 异常提醒通知器：仅当目标应用更新导致关键 Hook 失败时发出一次系统通知；
 * 全部 Hook 成功时完全静默，不打扰用户。
 */
final class HookAlertNotifier {

    private static final String TAG = "OHealthFluidUnlock";
    private static final String CHANNEL_ID = "ohealth_fluid_hook_alert";
    private static final String CHANNEL_NAME = "流体云模块适配提醒";
    private static final int NOTIF_ID_BASE = 0x4F484640;

    private static final Set<String> ALERTED = ConcurrentHashMap.newKeySet();

    private HookAlertNotifier() {
    }

    static void notifyIfFailed(Context ctx, String appLabel, String pkg, List<String> failedHooks) {
        if (ctx == null || failedHooks == null || failedHooks.isEmpty()) {
            return;
        }
        final String ver = resolveVersionName(ctx, pkg);
        final String dedupKey = pkg + "@" + ver;
        if (!ALERTED.add(dedupKey)) {
            return;
        }
        try {
            final NotificationManager nm =
                    (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                final NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("目标应用更新导致流体云模块部分 Hook 失效时提醒");
                nm.createNotificationChannel(ch);
            }

            final StringBuilder detail = new StringBuilder();
            for (int i = 0; i < failedHooks.size(); i++) {
                if (i > 0) detail.append("、");
                detail.append(failedHooks.get(i));
            }
            final String title = "流体云 Hook 适配异常：" + appLabel + (ver.isEmpty() ? "" : (" " + ver));
            final String body = "检测到 " + failedHooks.size() + " 项关键 Hook 失败（应用可能已更新）："
                    + detail;

            final Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(ctx, CHANNEL_ID)
                    : new Notification.Builder(ctx);
            nb.setSmallIcon(ctx.getApplicationInfo().icon)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setAutoCancel(true);

            final int notifId = NOTIF_ID_BASE + (Math.abs(pkg.hashCode()) % 100);
            nm.notify(notifId, nb.build());
            Log.w(TAG, "[ALERT] posted hook failure notification: " + title + " -> " + detail);
        } catch (Throwable t) {
            Log.w(TAG, "[ALERT] failed to post notification: " + t);
        }
    }

    private static String resolveVersionName(Context ctx, String pkg) {
        try {
            final PackageInfo pi = ctx.getPackageManager().getPackageInfo(pkg, 0);
            return pi != null && pi.versionName != null ? pi.versionName : "";
        } catch (Throwable ignored) {
            return "";
        }
    }
}
