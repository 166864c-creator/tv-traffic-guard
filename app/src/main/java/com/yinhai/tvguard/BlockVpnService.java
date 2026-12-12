package com.yinhai.tvguard;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Set;

/**
 * 禁网黑洞：用系统 VpnService 只把禁网名单里应用的流量引进本机隧道，
 * 然后全部丢弃。效果是这些应用彻底断网（上行下行都断），偷宽带自然停。
 * 其他应用不进隧道，不受影响。
 *
 * 说明：安卓普通应用没法只掐某个应用的上行、保留下行（那需要 root 改
 * 防火墙，或者自己转发全部流量，容易把视频弄坏）。断网是无 root 下
 * 可靠的做法，适合“不用但偷传”的应用；想看时恢复联网即可。
 * 注意：同一时间只能开一个 VPN，开了这个，别的 VPN/梯子会被顶掉。
 */
public class BlockVpnService extends VpnService {

    public static final String ACTION_STOP = "com.yinhai.tvguard.BLOCK_STOP";
    public static volatile boolean running = false;

    private ParcelFileDescriptor tun;
    private Thread reader;
    private volatile boolean alive = false;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopTunnel();
            stopSelf();
            return START_NOT_STICKY;
        }
        startTunnel();
        return START_STICKY;
    }

    private void startTunnel() {
        stopTunnel();
        Set<String> blocked = TrafficEngine.get(this).blockedPkgs();
        if (blocked.isEmpty()) {
            stopSelf();
            return;
        }
        Builder builder = new Builder();
        builder.setSession("电视流量守卫禁网");
        builder.setMtu(1500);
        builder.addAddress("10.10.10.2", 32);
        builder.addRoute("0.0.0.0", 0);
        builder.addDnsServer("223.5.5.5");
        int added = 0;
        for (String pkg : blocked) {
            try {
                builder.addAllowedApplication(pkg);
                added++;
            } catch (PackageManager.NameNotFoundException ignored) {
                // 应用已卸载，跳过
            }
        }
        if (added == 0) {
            stopSelf();
            return;
        }
        try {
            tun = builder.establish();
        } catch (Exception e) {
            tun = null;
        }
        if (tun == null) {
            running = false;
            stopSelf();
            return;
        }
        alive = true;
        running = true;
        final ParcelFileDescriptor fd = tun;
        reader = new Thread(new Runnable() {
            @Override public void run() {
                byte[] buf = new byte[32767];
                FileInputStream in = new FileInputStream(fd.getFileDescriptor());
                try {
                    while (alive) {
                        int n = in.read(buf);   // 读出来直接丢弃，就是黑洞
                        if (n < 0) break;
                    }
                } catch (IOException ignored) {
                }
            }
        }, "block-vpn-reader");
        reader.setDaemon(true);
        reader.start();
        TrafficEngine.get(this).addLog("禁网已开启：" + added + " 个应用断网");
    }

    private void stopTunnel() {
        alive = false;
        running = false;
        if (tun != null) {
            try { tun.close(); } catch (IOException ignored) {}
            tun = null;
        }
    }

    @Override public void onRevoke() {
        stopTunnel();
        stopSelf();
        super.onRevoke();
    }

    @Override public void onDestroy() {
        stopTunnel();
        super.onDestroy();
    }
}
