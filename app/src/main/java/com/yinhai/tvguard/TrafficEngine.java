package com.yinhai.tvguard;

import android.app.AppOpsManager;
import android.app.usage.NetworkStats;
import android.app.usage.NetworkStatsManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.TrafficStats;
import android.os.Process;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 流量采样引擎。
 *
 * 原理（无需 root、无需联网权限）：
 *  - “真上行/真下行”取 TrafficStats.getTotalTxBytes()/getTotalRxBytes()，
 *    这是所有网卡真正进出设备的字节数，不含本机回环。
 *  - 每个应用取 TrafficStats.getUidTxBytes(uid)/getUidRxBytes(uid)，
 *    这是该应用（含本机回环转发）的字节数。安卓 10 以后系统不让读其他
 *    应用的这个计数，此时改用 NetworkStatsManager（需用户开“使用情况
 *    访问权限”），安卓 9 机顶盒走前一条路，不用授权。
 *  - “本机转发” ≈ 各应用上行之和 − 真上行，钳制为不小于 0。
 *    看网盘/本地投屏时应用内部转发会把这一项抬高，但数据没出电视，
 *    所以报警只看真上行，不会因为本机转发误报。
 *  - 报警有效上行 = 真上行 − 白名单应用的上行速率。
 */
public final class TrafficEngine {

    public static final String PREFS = "tvguard";
    public static final String KEY_THRESHOLD_KB = "threshold_kb";
    public static final String KEY_ALERT = "alert_enabled";
    public static final String KEY_OVERLAY = "overlay_enabled";
    public static final String KEY_BOOT = "boot_enabled";
    public static final String KEY_OVERLAY_SIZE = "overlay_size";      // 0小 1中 2大
    public static final String KEY_OVERLAY_POS = "overlay_pos";        // 0右上 1左上 2右下
    public static final String KEY_WHITELIST = "whitelist_pkgs";
    public static final String KEY_BLOCKED = "blocked_pkgs";
    public static final String KEY_LOG = "alert_log";

    public static final class AppTraffic {
        public String name;
        public String pkg;
        public int uid;
        public double upRate;      // B/s
        public double downRate;    // B/s
        public long totalUp;       // 本次监控以来累计上传 B
        public long totalDown;     // 本次监控以来累计下载 B
        public boolean whitelisted;
    }

    public interface AlertListener {
        void onAlert(double effectiveUpRate, AppTraffic topApp);
    }

    private static TrafficEngine instance;

    public static synchronized TrafficEngine get(Context ctx) {
        if (instance == null) instance = new TrafficEngine(ctx.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final SharedPreferences prefs;

    // 快照（UI 线程读，采样线程写）
    public volatile double upRate, downRate, localRate, effectiveUpRate;
    public volatile double peakUpRate;
    public volatile long totalUp, totalDown;
    public volatile long startedAt;
    public volatile boolean running;
    public volatile List<AppTraffic> ranking = new ArrayList<>();
    public volatile AppTraffic topApp;
    /** 应用排行数据是否可读（新安卓没开使用情况访问权限时为 false）。 */
    public volatile boolean uidStatsAvailable = true;
    /** 排行数据来源诊断，显示在排行页方便排查。 */
    public volatile String uidDebug = "";

    private final Map<Integer, long[]> lastUid = new HashMap<>();   // uid -> {tx, rx}
    private final Map<Integer, long[]> accUid = new HashMap<>();    // uid -> {up, down} 累计
    private final Map<Integer, AppTraffic> byUid = new HashMap<>();
    private long lastTotalTx = -1, lastTotalRx = -1, lastTime = 0;
    private int overCount = 0;
    private long lastNetStatsAt = 0;
    private Map<Integer, long[]> cachedNetStats = null;
    private long lastUidTime = 0;
    private String lastSource = "";
    private long lastAlertAt = 0;
    private AlertListener alertListener;

    private TrafficEngine(Context ctx) {
        this.ctx = ctx;
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public SharedPreferences prefs() { return prefs; }
    public void setAlertListener(AlertListener l) { alertListener = l; }

    public int thresholdKb() { return prefs.getInt(KEY_THRESHOLD_KB, 80); }
    public boolean alertEnabled() { return prefs.getBoolean(KEY_ALERT, true); }
    public boolean overlayEnabled() { return prefs.getBoolean(KEY_OVERLAY, false); }
    public boolean bootEnabled() { return prefs.getBoolean(KEY_BOOT, true); }

    public Set<String> whitelist() {
        return new HashSet<>(prefs.getStringSet(KEY_WHITELIST, new HashSet<String>()));
    }

    public void setWhitelisted(String pkg, boolean on) {
        Set<String> s = whitelist();
        if (on) s.add(pkg); else s.remove(pkg);
        prefs.edit().putStringSet(KEY_WHITELIST, s).apply();
    }

    public Set<String> blockedPkgs() {
        return new HashSet<>(prefs.getStringSet(KEY_BLOCKED, new HashSet<String>()));
    }

    public void setBlocked(String pkg, boolean on) {
        Set<String> set = blockedPkgs();
        if (on) set.add(pkg); else set.remove(pkg);
        prefs.edit().putStringSet(KEY_BLOCKED, set).apply();
    }

    public synchronized void resetStats() {
        lastUid.clear(); accUid.clear(); byUid.clear();
        lastNetStatsAt = 0; cachedNetStats = null; lastUidTime = 0;
        lastTotalTx = lastTotalRx = -1; lastTime = 0;
        upRate = downRate = localRate = effectiveUpRate = peakUpRate = 0;
        totalUp = totalDown = 0; overCount = 0;
        startedAt = System.currentTimeMillis();
        ranking = new ArrayList<>(); topApp = null;
    }

    /** 是否已开“使用情况访问权限”（新安卓读应用排行需要）。 */
    public boolean hasUsageAccess() {
        try {
            AppOpsManager ops = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            if (ops == null) return false;
            int mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(), ctx.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 用 NetworkStatsManager 读每个 uid 的累计流量（WiFi + 移动数据）。
     * 返回 uid -> {tx, rx}；没权限或失败返回 null。4 秒内复用缓存，
     * 返回的 map 与上次是同一个对象时表示没有新数据。
     */
    private Map<Integer, long[]> queryNetworkStats(long now) {
        if (cachedNetStats != null && now - lastNetStatsAt < 4000) return cachedNetStats;
        try {
            NetworkStatsManager nsm =
                    (NetworkStatsManager) ctx.getSystemService(Context.NETWORK_STATS_SERVICE);
            if (nsm == null) return null;
            Map<Integer, long[]> map = new HashMap<>();
            int[] types = {ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE};
            for (int type : types) {
                NetworkStats stats = null;
                try {
                    stats = nsm.querySummary(type, null, 0, now);
                    NetworkStats.Bucket bucket = new NetworkStats.Bucket();
                    while (stats.hasNextBucket()) {
                        stats.getNextBucket(bucket);
                        int uid = bucket.getUid();
                        if (uid < 0) continue;
                        long[] v = map.get(uid);
                        if (v == null) { v = new long[2]; map.put(uid, v); }
                        v[0] += bucket.getTxBytes();
                        v[1] += bucket.getRxBytes();
                    }
                } catch (Exception ignored) {
                    // 某个网络类型读不到就跳过，另一个还能用
                } finally {
                    if (stats != null) stats.close();
                }
            }
            if (map.isEmpty()) return null;
            cachedNetStats = map;
            lastNetStatsAt = now;
            return map;
        } catch (Exception e) {
            return null;
        }
    }

    /** 兜底读法一：/proc/net/xt_qtaguid/stats（老安卓内核的按 uid 统计）。 */
    private Map<Integer, long[]> readQtaguid() {
        try {
            BufferedReader br = new BufferedReader(
                    new FileReader("/proc/net/xt_qtaguid/stats"));
            Map<Integer, long[]> map = new HashMap<>();
            String line;
            boolean first = true;
            while ((line = br.readLine()) != null) {
                if (first) { first = false; continue; }   // 表头
                String[] f = line.trim().split("\\s+");
                if (f.length < 9) continue;
                try {
                    long uidTag = Long.parseLong(f[3]);
                    int uid = (int) (uidTag & 0xffffffffL);
                    long rx = Long.parseLong(f[5]);
                    long tx = Long.parseLong(f[7]);
                    long[] v = map.get(uid);
                    if (v == null) { v = new long[2]; map.put(uid, v); }
                    v[0] += tx; v[1] += rx;
                } catch (NumberFormatException ignored) {}
            }
            br.close();
            return map.isEmpty() ? null : map;
        } catch (Exception e) {
            return null;
        }
    }

    /** 兜底读法二：/proc/uid_stat/<uid>/tcp_snd|tcp_rcv（更老的安卓）。 */
    private Map<Integer, long[]> readUidStat(Map<Integer, ApplicationInfo> uidApp) {
        Map<Integer, long[]> map = new HashMap<>();
        for (Integer uid : uidApp.keySet()) {
            try {
                long tx = readLongFile("/proc/uid_stat/" + uid + "/tcp_snd");
                long rx = readLongFile("/proc/uid_stat/" + uid + "/tcp_rcv");
                if (tx >= 0 || rx >= 0) {
                    map.put(uid, new long[]{Math.max(0, tx), Math.max(0, rx)});
                }
            } catch (Exception ignored) {}
        }
        return map.isEmpty() ? null : map;
    }

    private static long readLongFile(String path) {
        try {
            BufferedReader br = new BufferedReader(new FileReader(new File(path)));
            String line = br.readLine();
            br.close();
            return line == null ? -1 : Long.parseLong(line.trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static long sumCounters(Map<Integer, long[]> map) {
        long sum = 0;
        if (map != null) for (long[] v : map.values()) sum += v[0] + v[1];
        return sum;
    }

    /** 采样一次，由 MonitorService 每 2 秒调用。 */
    public synchronized void sample() {
        long now = System.currentTimeMillis();
        if (startedAt == 0) startedAt = now;

        long totalTx = TrafficStats.getTotalTxBytes();
        long totalRx = TrafficStats.getTotalRxBytes();
        if (totalTx == TrafficStats.UNSUPPORTED) totalTx = 0;
        if (totalRx == TrafficStats.UNSUPPORTED) totalRx = 0;

        // 枚举应用（同 uid 的应用合并，取第一个名字）
        PackageManager pm = ctx.getPackageManager();
        List<ApplicationInfo> apps;
        try {
            apps = pm.getInstalledApplications(0);
        } catch (Exception e) {
            apps = new ArrayList<>();
        }
        Map<Integer, ApplicationInfo> uidApp = new HashMap<>();
        for (ApplicationInfo ai : apps) {
            if (!uidApp.containsKey(ai.uid)) uidApp.put(ai.uid, ai);
        }

        double dt = lastTime == 0 ? 0 : (now - lastTime) / 1000.0;
        Set<String> white = whitelist();
        double sumUidUpRate = 0, whiteUpRate = 0;
        List<AppTraffic> list = new ArrayList<>();

        // 先读每个应用的累计计数。安卓 10+ 读不到其他应用的，改走系统流量统计。
        Map<Integer, long[]> counters = new HashMap<>();
        int supported = 0;
        for (Integer uid : uidApp.keySet()) {
            long tx = TrafficStats.getUidTxBytes(uid);
            long rx = TrafficStats.getUidRxBytes(uid);
            if (tx == TrafficStats.UNSUPPORTED && rx == TrafficStats.UNSUPPORTED) continue;
            supported++;
            counters.put(uid, new long[]{Math.max(0, tx), Math.max(0, rx)});
        }
        boolean uidFresh = true;
        double uidDt = lastUidTime == 0 ? 0 : (now - lastUidTime) / 1000.0;
        // 有的盒子不返回“不支持”，而是全返回 0，也算读不到
        boolean trafficStatsUseless = uidApp.size() > 10
                && (supported <= 2 || sumCounters(counters) == 0);
        if (trafficStatsUseless) {
            Map<Integer, long[]> fallback = readQtaguid();
            String source = "内核统计";
            if (sumCounters(fallback) == 0) {
                fallback = readUidStat(uidApp);
                source = "uid_stat";
            }
            if (sumCounters(fallback) == 0) {
                // 不管权限开没开都试一次：有的盒子不拦，没开权限的手机会失败
                fallback = queryNetworkStats(now);
                source = "系统流量统计";
                if (fallback != null) {
                    uidFresh = lastUidTime == 0 || now - lastNetStatsAt < 2000;
                }
            }
            if (sumCounters(fallback) > 0) {
                uidStatsAvailable = true;
                counters = fallback;
                uidDebug = "数据来源：" + source + "，可读 " + counters.size()
                        + " 个应用";
            } else {
                uidStatsAvailable = false;
                uidDebug = "数据来源：读不到（TrafficStats 可读 " + supported + "/"
                        + uidApp.size() + " 个应用，使用情况访问权限"
                        + (hasUsageAccess() ? "已开" : "未开") + "）";
            }
        } else {
            uidStatsAvailable = true;
            uidDebug = "数据来源：TrafficStats，可读 " + supported + "/"
                    + uidApp.size() + " 个应用";
        }
        if (uidFresh) lastUidTime = now;
        if (!uidDebug.equals(lastSource)) {
            // 数据来源变了，计数基准不一样，清掉旧基准避免跳出假的大流量
            if (!lastSource.isEmpty()) { lastUid.clear(); lastUidTime = now; uidDt = 0; }
            lastSource = uidDebug;
        }

        // 特殊 uid 也进排行：ADB 投屏（甲壳虫把电视画面传到手机）走 shell，
        // 不显示的话总上行很高、排行却对不上，还会误报。
        int[] specialUids = {2000, 1000, 0};
        for (int suid : specialUids) {
            if (counters.containsKey(suid) && !uidApp.containsKey(suid)) {
                ApplicationInfo ai = new ApplicationInfo();
                ai.packageName = "special:" + suid;
                ai.uid = suid;
                uidApp.put(suid, ai);
            }
        }

        for (Map.Entry<Integer, ApplicationInfo> e : uidApp.entrySet()) {
            int uid = e.getKey();
            long[] counter = counters.get(uid);
            if (counter == null) continue;
            long tx = counter[0];
            long rx = counter[1];

            AppTraffic at = byUid.get(uid);
            if (at == null) {
                at = new AppTraffic();
                at.uid = uid;
                at.pkg = e.getValue().packageName;
                CharSequence label = null;
                try { label = pm.getApplicationLabel(e.getValue()); } catch (Exception ignored) {}
                if (at.pkg.equals("special:2000")) at.name = "ADB投屏/调试（甲壳虫等）";
                else if (at.pkg.equals("special:1000")) at.name = "系统";
                else if (at.pkg.equals("special:0")) at.name = "系统底层";
                else at.name = label != null ? label.toString() : at.pkg;
                byUid.put(uid, at);
            }
            at.whitelisted = white.contains(at.pkg);

            long[] last = lastUid.get(uid);
            long[] acc = accUid.get(uid);
            if (acc == null) { acc = new long[2]; accUid.put(uid, acc); }
            double up = 0, down = 0;
            if (uidFresh && last != null && uidDt > 0) {
                long dTx = tx >= last[0] ? tx - last[0] : tx;   // 计数器重置（重启）时按当前值
                long dRx = rx >= last[1] ? rx - last[1] : rx;
                acc[0] += dTx; acc[1] += dRx;
                up = dTx / uidDt; down = dRx / uidDt;
            }
            if (uidFresh) lastUid.put(uid, new long[]{tx, rx});
            if (uidFresh) {
                at.upRate = smooth(at.upRate, up);
                at.downRate = smooth(at.downRate, down);
            }
            at.totalUp = acc[0];
            at.totalDown = acc[1];
            sumUidUpRate += up;
            if (at.whitelisted) whiteUpRate += up;
            if (at.totalUp > 0 || at.totalDown > 0 || at.upRate > 0 || at.downRate > 0) list.add(at);
        }

        if (dt > 0 && lastTotalTx >= 0) {
            long dTx = totalTx >= lastTotalTx ? totalTx - lastTotalTx : totalTx;
            long dRx = totalRx >= lastTotalRx ? totalRx - lastTotalRx : totalRx;
            totalUp += dTx; totalDown += dRx;
            double rawUp = dTx / dt, rawDown = dRx / dt;
            upRate = smooth(upRate, rawUp);
            downRate = smooth(downRate, rawDown);
            double rawLocal = Math.max(0, sumUidUpRate - rawUp);
            localRate = smooth(localRate, rawLocal);
            effectiveUpRate = Math.max(0, upRate - whiteUpRate);
            if (upRate > peakUpRate) peakUpRate = upRate;
        }
        lastTotalTx = totalTx; lastTotalRx = totalRx; lastTime = now;

        Collections.sort(list, new Comparator<AppTraffic>() {
            @Override public int compare(AppTraffic a, AppTraffic b) {
                int c = Double.compare(b.upRate, a.upRate);
                return c != 0 ? c : Long.compare(b.totalUp, a.totalUp);
            }
        });
        ranking = list;
        topApp = list.isEmpty() ? null : list.get(0);

        checkAlert(now);
    }

    private static double smooth(double oldV, double newV) {
        if (oldV == 0) return newV;
        return oldV * 0.45 + newV * 0.55;
    }

    private void checkAlert(long now) {
        if (!alertEnabled()) { overCount = 0; return; }
        double line = thresholdKb() * 1024.0;
        if (effectiveUpRate > line) {
            overCount++;
            // 连续 3 次采样（约 6 秒）超线才报警，避免瞬时尖峰误报
            if (overCount >= 3 && now - lastAlertAt > 5 * 60 * 1000L) {
                lastAlertAt = now;
                overCount = 0;
                AppTraffic top = topApp;
                String who = top != null ? top.name : "未知应用";
                addLog("上行 " + fmtRate(effectiveUpRate) + " 超过报警线 "
                        + thresholdKb() + " KB/s，最可疑：" + who
                        + (top != null ? "（" + top.pkg + "，↑" + fmtRate(top.upRate) + "）" : ""));
                if (alertListener != null) alertListener.onAlert(effectiveUpRate, top);
            }
        } else {
            overCount = 0;
        }
    }

    public void addLog(String msg) {
        String time = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date());
        String old = prefs.getString(KEY_LOG, "");
        String[] lines = old.isEmpty() ? new String[0] : old.split("\n");
        StringBuilder sb = new StringBuilder();
        sb.append(time).append("  ").append(msg);
        int keep = Math.min(lines.length, 99);
        for (int i = 0; i < keep; i++) sb.append("\n").append(lines[i]);
        prefs.edit().putString(KEY_LOG, sb.toString()).apply();
    }

    public String logText() {
        String s = prefs.getString(KEY_LOG, "");
        return s.isEmpty() ? "还没有报警记录。\n\n上行持续超过报警线约 6 秒，这里会记一条，并弹出提醒。" : s;
    }

    public void clearLog() { prefs.edit().remove(KEY_LOG).apply(); }

    public static String fmtRate(double bps) {
        if (bps < 1024) return String.format(Locale.CHINA, "%.0f B/s", bps);
        if (bps < 1024 * 1024) return String.format(Locale.CHINA, "%.1f KB/s", bps / 1024);
        return String.format(Locale.CHINA, "%.2f MB/s", bps / 1024 / 1024);
    }

    public static String fmtBytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.CHINA, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.CHINA, "%.1f MB", b / 1024.0 / 1024);
        return String.format(Locale.CHINA, "%.2f GB", b / 1024.0 / 1024 / 1024);
    }
}
