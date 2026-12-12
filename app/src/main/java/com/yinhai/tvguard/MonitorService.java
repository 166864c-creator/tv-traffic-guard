package com.yinhai.tvguard;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

/** 后台监控服务：每 2 秒采样一次，更新通知栏和悬浮窗，超线报警。 */
public class MonitorService extends Service {

    public static final String ACTION_STOP = "com.yinhai.tvguard.STOP";
    public static final String ACTION_REFRESH_OVERLAY = "com.yinhai.tvguard.REFRESH_OVERLAY";
    private static final String CH_MONITOR = "monitor";
    private static final String CH_ALERT = "alert";
    private static final int NOTI_ID = 1;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TrafficEngine engine;
    private WindowManager wm;
    private TextView overlay;
    private boolean overlayAdded = false;

    private int tickCount = 0;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            engine.sample();
            // 后台看守：每 30 秒清理一次管控名单应用的后台进程。
            // 盒子用不了 VPN 时靠这个压偷传；应用在前台使用时不会被杀。
            if (++tickCount % 15 == 0) {
                java.util.Set<String> blocked = engine.blockedPkgs();
                if (!blocked.isEmpty()) {
                    ActivityManager am =
                            (ActivityManager) getSystemService(ACTIVITY_SERVICE);
                    if (am != null) {
                        for (String pkg : blocked) {
                            try { am.killBackgroundProcesses(pkg); }
                            catch (Exception ignored) {}
                        }
                    }
                }
            }
            updateNotification();
            updateOverlay();
            handler.postDelayed(this, 2000);
        }
    };

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, MonitorService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, MonitorService.class);
        i.setAction(ACTION_STOP);
        ctx.startService(i);
    }

    @Override public void onCreate() {
        super.onCreate();
        engine = TrafficEngine.get(this);
        engine.running = true;
        createChannels();
        startForeground(NOTI_ID, buildNotification("正在监控上行…"));
        engine.setAlertListener(new TrafficEngine.AlertListener() {
            @Override public void onAlert(final double rate, final TrafficEngine.AppTraffic top) {
                handler.post(new Runnable() {
                    @Override public void run() {
                        String who = top != null ? top.name : "未知应用";
                        Toast.makeText(MonitorService.this,
                                "⚠ 上行异常 " + TrafficEngine.fmtRate(rate) + "，最可疑：" + who,
                                Toast.LENGTH_LONG).show();
                        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                        if (nm != null) {
                            Notification n = new Notification.Builder(MonitorService.this, CH_ALERT)
                                    .setSmallIcon(R.drawable.ic_stat)
                                    .setContentTitle("电视上行异常")
                                    .setContentText("上行 " + TrafficEngine.fmtRate(rate) + "，最可疑：" + who + "。打开电视流量守卫看排行。")
                                    .setContentIntent(openAppIntent())
                                    .setAutoCancel(true)
                                    .build();
                            nm.notify(2, n);
                        }
                    }
                });
            }
        });
        handler.post(tick);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            engine.running = false;
            removeOverlay();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_REFRESH_OVERLAY.equals(intent.getAction())) {
            removeOverlay();
            updateOverlay();
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(tick);
        removeOverlay();
        engine.running = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel c1 = new NotificationChannel(CH_MONITOR, "流量监控", NotificationManager.IMPORTANCE_LOW);
        c1.setDescription("常驻显示当前上下行速率");
        nm.createNotificationChannel(c1);
        NotificationChannel c2 = new NotificationChannel(CH_ALERT, "上行报警", NotificationManager.IMPORTANCE_HIGH);
        c2.setDescription("上行持续超线时提醒");
        nm.createNotificationChannel(c2);
    }

    private PendingIntent openAppIntent() {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH_MONITOR)
                : new Notification.Builder(this);
        return b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("电视流量守卫")
                .setContentText(text)
                .setContentIntent(openAppIntent())
                .setOngoing(true)
                .build();
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        String text = "↑ " + TrafficEngine.fmtRate(engine.upRate)
                + "   ↓ " + TrafficEngine.fmtRate(engine.downRate)
                + "   累计上传 " + TrafficEngine.fmtBytes(engine.totalUp);
        nm.notify(NOTI_ID, buildNotification(text));
    }

    // ---------- 悬浮窗 ----------
    private void updateOverlay() {
        if (!engine.overlayEnabled()) { removeOverlay(); return; }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) { removeOverlay(); return; }
        if (!overlayAdded) addOverlay();
        if (overlay == null) return;
        boolean over = engine.effectiveUpRate > engine.thresholdKb() * 1024.0;
        overlay.setText("↑ " + TrafficEngine.fmtRate(engine.upRate)
                + "  ↓ " + TrafficEngine.fmtRate(engine.downRate)
                + (over ? "  ⚠" : ""));
        overlay.setTextColor(over ? Color.parseColor("#FF8A80") : Color.parseColor("#A5D6A7"));
    }

    private void addOverlay() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return;
        overlay = new TextView(this);
        int sizePref = engine.prefs().getInt(TrafficEngine.KEY_OVERLAY_SIZE, 1);
        overlay.setTextSize(sizePref == 0 ? 13 : sizePref == 2 ? 20 : 16);
        overlay.setPadding(24, 10, 24, 10);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#CC0E1622"));
        bg.setCornerRadius(28);
        bg.setStroke(1, Color.parseColor("#44546B"));
        overlay.setBackground(bg);

        int pos = engine.prefs().getInt(TrafficEngine.KEY_OVERLAY_POS, 0);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = pos == 1 ? Gravity.TOP | Gravity.START
                : pos == 2 ? Gravity.BOTTOM | Gravity.END
                : Gravity.TOP | Gravity.END;
        lp.x = 24; lp.y = 24;
        try {
            wm.addView(overlay, lp);
            overlayAdded = true;
        } catch (Exception e) {
            overlay = null;
            overlayAdded = false;
        }
    }

    private void removeOverlay() {
        if (overlayAdded && wm != null && overlay != null) {
            try { wm.removeView(overlay); } catch (Exception ignored) {}
        }
        overlay = null;
        overlayAdded = false;
    }
}
