package com.yinhai.tvguard;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 电视流量守卫主界面。纯代码布局，遥控器方向键 + 确认键操作：
 * 方向键移动焦点，确认键选择，返回键回总览（总览页再按返回退出，监控继续在后台跑）。
 */
public class MainActivity extends Activity {

    private static final int BG = Color.parseColor("#0E1622");
    private static final int CARD = Color.parseColor("#1A2636");
    private static final int TEXT = Color.parseColor("#F2E9D8");
    private static final int MUTED = Color.parseColor("#9FB0C3");
    private static final int ACCENT = Color.parseColor("#FFB74D");
    private static final int GREEN = Color.parseColor("#81C784");
    private static final int RED = Color.parseColor("#E57373");

    private static final String[] TABS = {"总览", "应用排行", "预警设置", "外观", "日志", "帮助"};
    private static final int[] THRESHOLD_STEPS = {10, 20, 40, 80, 150, 300, 500, 1024};

    private TrafficEngine engine;
    private LinearLayout content;
    private TextView statusPill;
    private final List<Button> tabButtons = new ArrayList<>();
    private int tab = 0;

    // 总览页可刷新控件
    private TextView tvUp, tvDown, tvLocal, tvPeak, tvTotal, tvTop;
    // 排行页可刷新控件
    private final List<TextView> rankRows = new ArrayList<>();
    private int rankCount = -1;
    private final java.util.Map<String, Drawable> iconCache = new java.util.HashMap<>();

    /** 取应用图标（带缓存），取不到返回 null。 */
    private Drawable appIcon(String pkg) {
        Drawable d = iconCache.get(pkg);
        if (d != null) return d;
        try {
            d = getPackageManager().getApplicationIcon(pkg);
            d.setBounds(0, 0, dp(52), dp(52));
            iconCache.put(pkg, d);
            return d;
        } catch (Exception e) {
            return null;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refreshDynamic();
            handler.postDelayed(this, 2000);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = TrafficEngine.get(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        MonitorService.start(this);   // 打开就开始监控
        buildUi();
        showTab(0);
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(refresher);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(refresher);
        super.onPause();
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && tab != 0) {
            showTab(0);
            tabButtons.get(0).requestFocus();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 2) {
            if (resultCode == RESULT_OK) {
                startService(new Intent(this, BlockVpnService.class));
                toast("禁网已开启，名单里的应用断网了");
            } else {
                toast("没同意 VPN 授权，禁网没开起来");
            }
            showTab(tab);
        }
    }

    /** 名单非空就确保禁网 VPN 在跑（首次要用户同意系统弹窗），空了就停。 */
    private void ensureBlockVpn() {
        if (engine.blockedPkgs().isEmpty()) {
            Intent i = new Intent(this, BlockVpnService.class);
            i.setAction(BlockVpnService.ACTION_STOP);
            startService(i);
            return;
        }
        Intent prepare = VpnService.prepare(this);
        if (prepare != null) {
            startActivityForResult(prepare, 2);
        } else {
            startService(new Intent(this, BlockVpnService.class));
        }
    }

    private void toggleBlocked(String pkg, String name) {
        boolean now = !engine.blockedPkgs().contains(pkg);
        engine.setBlocked(pkg, now);
        toast(now ? name + " 已加入管控名单，后台会被自动清理"
                : name + " 已移出管控名单");
        MonitorService.start(this);   // 看守在监控服务里跑
    }

    /** 选择要禁网的应用（排行读不到数据时也能用）。 */
    private void pickBlockedApp() {
        final PackageManager pm = getPackageManager();
        List<ApplicationInfo> apps = new ArrayList<>();
        for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
            if (ai.packageName.equals(getPackageName())) continue;
            boolean system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                    && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
            if (!system) apps.add(ai);
        }
        final java.util.Set<String> blocked = engine.blockedPkgs();
        Collections.sort(apps, new Comparator<ApplicationInfo>() {
            @Override public int compare(ApplicationInfo a, ApplicationInfo b) {
                boolean ba = blocked.contains(a.packageName);
                boolean bb = blocked.contains(b.packageName);
                if (ba != bb) return ba ? -1 : 1;
                return String.valueOf(pm.getApplicationLabel(a))
                        .compareTo(String.valueOf(pm.getApplicationLabel(b)));
            }
        });
        final List<ApplicationInfo> list = apps;
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            ApplicationInfo ai = list.get(i);
            items[i] = (blocked.contains(ai.packageName) ? "✓ 已管控  " : "○ 未管控  ")
                    + pm.getApplicationLabel(ai);
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(
                this, android.R.layout.simple_list_item_1, items) {
            @Override public View getView(int pos, View convertView,
                                          android.view.ViewGroup parent) {
                TextView tv = (TextView) super.getView(pos, convertView, parent);
                tv.setTextSize(19);
                tv.setPadding(dp(18), dp(12), dp(18), dp(12));
                Drawable icon = appIcon(list.get(pos).packageName);
                if (icon != null) {
                    icon.setBounds(0, 0, dp(44), dp(44));
                    tv.setCompoundDrawables(icon, null, null, null);
                    tv.setCompoundDrawablePadding(dp(14));
                }
                return tv;
            }
        };
        new AlertDialog.Builder(this)
                .setTitle("选择要管控的应用（点一下切换）")
                .setAdapter(adapter, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        ApplicationInfo ai = list.get(which);
                        toggleBlocked(ai.packageName,
                                String.valueOf(pm.getApplicationLabel(ai)));
                        pickBlockedApp();
                    }
                })
                .setNegativeButton("完成", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) { showTab(tab); }
                })
                .show();
    }

    // ---------------- 界面骨架 ----------------
    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(36), dp(24), dp(36), dp(24));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("电视流量守卫", 34, TEXT, true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        statusPill = text("● 正常", 18, GREEN, true);
        header.addView(statusPill);
        root.addView(header);

        String ver = "";
        try { ver = " v" + getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception ignored) {}
        TextView sub = text("盯着电视有没有偷偷往外传数据 · 本机转发不出门，不会误报" + ver, 16, MUTED, false);
        sub.setPadding(0, dp(4), 0, dp(14));
        root.addView(sub);

        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            Button b = tvButton(TABS[i], 19);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showTab(idx); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(56), 1);
            lp.setMargins(dp(4), 0, dp(4), 0);
            tabRow.addView(b, lp);
            tabButtons.add(b);
        }
        root.addView(tabRow);

        TextView hint = text("遥控器：方向键移动 · 确认键选择 · 返回键回总览，总览页按返回键退出（监控继续）", 14, MUTED, false);
        hint.setPadding(dp(4), dp(8), 0, dp(8));
        root.addView(hint);

        ScrollView scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        setContentView(root);
        tabButtons.get(0).requestFocus();
    }

    private void showTab(int idx) {
        tab = idx;
        for (int i = 0; i < tabButtons.size(); i++) {
            tabButtons.get(i).setTextColor(i == idx ? ACCENT : TEXT);
        }
        content.removeAllViews();
        tvUp = tvDown = tvLocal = tvPeak = tvTotal = tvTop = null;
        rankRows.clear();
        rankCount = -1;
        switch (idx) {
            case 0: buildOverview(); break;
            case 1: buildRanking(); break;
            case 2: buildSettings(); break;
            case 3: buildAppearance(); break;
            case 4: buildLog(); break;
            default: buildHelp(); break;
        }
        refreshDynamic();
    }

    // ---------------- 总览 ----------------
    private void buildOverview() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        tvUp = bigValue("—");
        tvDown = bigValue("—");
        tvLocal = bigValue("—");
        row.addView(card("真上行 ↑", tvUp, "数据真正离开电视发到网上\n太高可能在偷偷上传（PCDN）"), weightLp());
        row.addView(card("真下行 ↓", tvDown, "从网上下载接收数据\n看视频时高是正常的"), weightLp());
        row.addView(card("本机转发 ↑", tvLocal, "数据没出电视\n看网盘/投屏时常见，不用担心"), weightLp());
        content.addView(row);

        tvPeak = text("", 17, MUTED, false);
        tvPeak.setPadding(dp(6), dp(14), 0, 0);
        tvPeak.setGravity(Gravity.END);
        content.addView(tvPeak);

        tvTotal = text("", 18, TEXT, false);
        tvTotal.setPadding(dp(6), dp(6), 0, 0);
        content.addView(tvTotal);

        tvTop = text("", 18, ACCENT, false);
        tvTop.setPadding(dp(6), dp(6), 0, dp(16));
        content.addView(tvTop);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button toggle = tvButton(engine.running ? "停止监控" : "开始监控", 18);
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (engine.running) MonitorService.stop(MainActivity.this);
                else MonitorService.start(MainActivity.this);
                toast(engine.running ? "已停止监控" : "已开始监控");
                handler.postDelayed(new Runnable() {
                    @Override public void run() { showTab(0); }
                }, 400);
            }
        });
        btnRow.addView(toggle, weightLp());

        Button overlayBtn = tvButton(engine.overlayEnabled() ? "关闭悬浮窗" : "打开悬浮窗", 18);
        overlayBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean on = !engine.overlayEnabled();
                engine.prefs().edit().putBoolean(TrafficEngine.KEY_OVERLAY, on).apply();
                if (on && Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(MainActivity.this)) {
                    toast("先在系统设置里允许“显示在其他应用上层”");
                    openOverlaySettings();
                }
                MonitorService.start(MainActivity.this);
                refreshOverlay();
                showTab(0);
            }
        });
        btnRow.addView(overlayBtn, weightLp());

        Button reset = tvButton("清零累计", 18);
        reset.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                engine.resetStats();
                toast("累计已清零，从现在重新算");
                refreshDynamic();
            }
        });
        btnRow.addView(reset, weightLp());
        content.addView(btnRow);
    }

    private LinearLayout card(String label, TextView value, String desc) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setPadding(dp(14), dp(18), dp(14), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(16));
        c.setBackground(bg);
        c.addView(text(label, 18, MUTED, true));
        c.addView(value);
        TextView d = text(desc, 14, MUTED, false);
        d.setGravity(Gravity.CENTER);
        c.addView(d);
        return c;
    }

    // ---------------- 应用排行 ----------------
    private void buildRanking() {
        TextView head = text("按上行速率排行（点某个应用可以强行停止 / 卸载 / 加白名单）", 17, MUTED, false);
        head.setPadding(dp(4), 0, 0, dp(10));
        content.addView(head);
        if (!engine.uidDebug.isEmpty()) {
            TextView dbg = text(engine.uidDebug, 14, MUTED, false);
            dbg.setPadding(dp(4), 0, 0, dp(8));
            content.addView(dbg);
        }
        Button pick = tvButton("选择要管控的应用（已管控 " + engine.blockedPkgs().size() + " 个）", 18);
        pick.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickBlockedApp(); }
        });
        content.addView(pick, blockLp());
        if (!engine.uidStatsAvailable) {
            TextView tip = text("这台设备是新安卓，系统不让直接读其他应用的流量，排行暂时是空的。\n"
                    + "点下面按钮，去系统设置里给“电视流量守卫”开“使用情况访问权限”，回来排行就有数据了。\n"
                    + "机顶盒要是没有这个设置页，用甲壳虫 ADB 助手连上盒子，执行：\n"
                    + "appops set com.yinhai.tvguard android:get_usage_stats allow", 17, ACCENT, false);
            tip.setPadding(dp(4), dp(6), dp(4), dp(12));
            content.addView(tip);
            Button grant = tvButton("去开使用情况访问权限", 18);
            grant.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try {
                        startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
                    } catch (Exception e) {
                        toast("这台设备没有使用情况访问设置页");
                    }
                }
            });
            content.addView(grant, blockLp());
        }
        List<TrafficEngine.AppTraffic> list = engine.ranking;
        rankCount = list.size();
        if (list.isEmpty()) {
            content.addView(text("刚开始监控，等几秒再看。\n如果一直是空的，按上面的提示开权限；总览的真上行不受影响，仍然可信。", 18, TEXT, false));
            return;
        }
        int shown = Math.min(list.size(), 30);
        for (int i = 0; i < shown; i++) {
            final TrafficEngine.AppTraffic at = list.get(i);
            Button row = tvButton(rankText(i, at), 17);
            row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            row.setPadding(dp(18), dp(10), dp(18), dp(10));
            Drawable icon = appIcon(at.pkg);
            if (icon != null) {
                row.setCompoundDrawables(icon, null, null, null);
                row.setCompoundDrawablePadding(dp(16));
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.setMargins(0, dp(3), 0, dp(3));
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { appActions(at); }
            });
            content.addView(row, lp);
            rankRows.add(row);
        }
    }

    private String rankText(int i, TrafficEngine.AppTraffic at) {
        return (i + 1) + ". " + at.name + (at.whitelisted ? "（白名单）" : "")
                + (engine.blockedPkgs().contains(at.pkg) ? "（已管控）" : "")
                + "   ↑" + TrafficEngine.fmtRate(at.upRate)
                + "   ↓" + TrafficEngine.fmtRate(at.downRate)
                + "   累计上传 " + TrafficEngine.fmtBytes(at.totalUp)
                + "\n     " + at.pkg;
    }

    private void appActions(final TrafficEngine.AppTraffic at) {
        final boolean white = at.whitelisted;
        final boolean blocked = engine.blockedPkgs().contains(at.pkg);
        String[] items = {
                blocked ? "移出管控名单" : "加入管控名单（后台自动清理，压偷传）",
                "打开应用设置（强行停止 / 卸载）",
                white ? "移出白名单" : "加入白名单（它的上行不报警）",
                "取消"
        };
        new AlertDialog.Builder(this)
                .setTitle(at.name)
                .setMessage("累计上传 " + TrafficEngine.fmtBytes(at.totalUp)
                        + "，当前 ↑" + TrafficEngine.fmtRate(at.upRate)
                        + "\n\n没在看视频、它却一直在上传，多半就是在偷宽带（PCDN）。\n强行停止后如果过一会儿又自己跑起来上传，直接卸载最干净。")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            toggleBlocked(at.pkg, at.name);
                            showTab(1);
                        } else if (which == 1) {
                            try {
                                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:" + at.pkg));
                                startActivity(i);
                            } catch (Exception e) {
                                toast("这台盒子打不开应用设置页");
                            }
                        } else if (which == 2) {
                            engine.setWhitelisted(at.pkg, !white);
                            toast(white ? "已移出白名单" : "已加入白名单");
                            showTab(1);
                        }
                    }
                })
                .show();
    }

    // ---------------- 预警设置 ----------------
    private void buildSettings() {
        content.addView(sectionTitle("报警线（真上行持续超过约 6 秒就报警）"));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        Button minus = tvButton("－ 降低", 18);
        final TextView val = text(engine.thresholdKb() + " KB/s", 26, ACCENT, true);
        val.setGravity(Gravity.CENTER);
        Button plus = tvButton("＋ 提高", 18);
        minus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { stepThreshold(-1); val.setText(engine.thresholdKb() + " KB/s"); }
        });
        plus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { stepThreshold(1); val.setText(engine.thresholdKb() + " KB/s"); }
        });
        row.addView(minus, weightLp());
        row.addView(val, weightLp());
        row.addView(plus, weightLp());
        content.addView(row);
        content.addView(text("参考：正常待机上行一般在几 KB/s；80 KB/s 约等于一小时偷传 280 MB。\n家里宽带上行小就调低些，误报多就调高些。", 15, MUTED, false));

        content.addView(sectionTitle("开关"));
        content.addView(toggleRow("上行报警提醒", TrafficEngine.KEY_ALERT, true, null));
        content.addView(toggleRow("开机自动监控", TrafficEngine.KEY_BOOT, true, null));
        content.addView(toggleRow("悬浮窗（右上角小窗显示速率）", TrafficEngine.KEY_OVERLAY, false, new Runnable() {
            @Override public void run() {
                if (engine.overlayEnabled() && Build.VERSION.SDK_INT >= 23
                        && !Settings.canDrawOverlays(MainActivity.this)) {
                    toast("先在系统设置里允许“显示在其他应用上层”");
                    openOverlaySettings();
                }
                MonitorService.start(MainActivity.this);
                refreshOverlay();
            }
        }));

        content.addView(sectionTitle("管控名单（不用 VPN）"));
        content.addView(text("名单里的应用，每 30 秒自动清理一次它的后台进程，偷传的后台服务会被反复掐掉；"
                + "你正在前台看它时不会被杀。运营商盒子用不了 VPN，所以默认走这个办法。"
                + "更彻底的一次性办法见帮助页的 ADB 命令：限制后台运行，或者直接暂停应用。", 15, MUTED, false));
        Button pick2 = tvButton("选择要管控的应用（已管控 " + engine.blockedPkgs().size() + " 个）", 18);
        pick2.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickBlockedApp(); }
        });
        content.addView(pick2, blockLp());
        Button vpnBtn = tvButton("开启禁网 VPN（盒子不支持就别点）", 17);
        vpnBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { ensureBlockVpn(); }
        });
        content.addView(vpnBtn, blockLp());

        Button perm = tvButton("去开悬浮窗权限（系统设置）", 17);
        perm.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openOverlaySettings(); }
        });
        content.addView(perm, blockLp());
    }

    private void stepThreshold(int dir) {
        int cur = engine.thresholdKb();
        int idx = 3;
        for (int i = 0; i < THRESHOLD_STEPS.length; i++) if (THRESHOLD_STEPS[i] == cur) idx = i;
        idx = Math.max(0, Math.min(THRESHOLD_STEPS.length - 1, idx + dir));
        engine.prefs().edit().putInt(TrafficEngine.KEY_THRESHOLD_KB, THRESHOLD_STEPS[idx]).apply();
    }

    private View toggleRow(String label, final String key, boolean def, final Runnable after) {
        final boolean[] state = {engine.prefs().getBoolean(key, def)};
        final Button b = tvButton(label + "：" + (state[0] ? "开" : "关"), 18);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(18), 0, dp(18), 0);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                state[0] = !state[0];
                engine.prefs().edit().putBoolean(key, state[0]).apply();
                b.setText(label + "：" + (state[0] ? "开" : "关"));
                if (after != null) after.run();
            }
        });
        b.setLayoutParams(blockLp());
        return b;
    }

    // ---------------- 外观 ----------------
    private void buildAppearance() {
        content.addView(sectionTitle("悬浮窗大小"));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] sizes = {"小", "中", "大"};
        for (int i = 0; i < sizes.length; i++) {
            final int v = i;
            Button b = tvButton(sizes[i], 18);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    engine.prefs().edit().putInt(TrafficEngine.KEY_OVERLAY_SIZE, v).apply();
                    refreshOverlay();
                    toast("悬浮窗大小已改");
                }
            });
            row.addView(b, weightLp());
        }
        content.addView(row);

        content.addView(sectionTitle("悬浮窗位置"));
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        String[] poss = {"右上角", "左上角", "右下角"};
        for (int i = 0; i < poss.length; i++) {
            final int v = i;
            Button b = tvButton(poss[i], 18);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    engine.prefs().edit().putInt(TrafficEngine.KEY_OVERLAY_POS, v).apply();
                    refreshOverlay();
                    toast("悬浮窗位置已改");
                }
            });
            row2.addView(b, weightLp());
        }
        content.addView(row2);
        content.addView(text("悬浮窗要在「预警设置」里打开，并给系统权限，才会显示。\n看视频时它会一直飘在角落，方便盯上行；嫌挡画面就关掉，报警照样有效。", 15, MUTED, false));
    }

    // ---------------- 日志 ----------------
    private void buildLog() {
        TextView log = text(engine.logText(), 17, TEXT, false);
        log.setPadding(dp(6), dp(4), dp(6), dp(16));
        content.addView(log);
        Button clear = tvButton("清空日志", 17);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                engine.clearLog();
                showTab(4);
            }
        });
        content.addView(clear, blockLp());
    }

    // ---------------- 帮助 ----------------
    private void buildHelp() {
        String help =
                "这软件是干什么的\n"
                + "有些电视应用会在后台偷偷用你家宽带的上行给别人传数据（叫 PCDN），"
                + "你没看视频它也在上传，拖慢网速、费电，运营商还可能限速甚至封宽带。"
                + "这个软件就是盯着上行，超线就报警，并告诉你最可疑是哪个应用。\n\n"
                + "怎么判断在偷宽带\n"
                + "1. 不看视频、电视待机时，真上行还长期几十 KB/s 以上；\n"
                + "2. 应用排行里某个应用累计上传特别多，你却很少用它；\n"
                + "3. 半夜日志里反复报警。\n"
                + "正常看视频时下行高、上行低；上行比下行还高，就很可疑。\n\n"
                + "发现了怎么办\n"
                + "去「应用排行」点那个应用 → 打开应用设置 → 先强行停止，观察上行降没降；"
                + "过一会儿又自己跑起来上传的，直接卸载。来路不明的“免费看电视”应用最常见。\n\n"
                + "几个说明\n"
                + "· 本机转发是估算值：应用内部转发（网盘、投屏）没出电视，不报警。\n"
                + "· 安卓不让普通应用直接杀掉别的进程，所以这里只能带你去系统设置里停/卸，这是系统限制，不是软件偷懒。\n"
                + "· 自己在用的上传（比如监控摄像头、云盘同步）可以加白名单，它的上行就不触发报警。\n"
                + "· 盒子用不了 VPN 时，用甲壳虫 ADB 助手连上盒子执行命令更彻底（把下面命令里的包名换成要管的应用包名，排行页每个应用下面写着包名）：\n"
                + "限制后台运行（前台还能看，后台偷传被压）：\n"
                + "appops set 包名 RUN_ANY_IN_BACKGROUND ignore\n"
                + "appops set 包名 RUN_IN_BACKGROUND ignore\n"
                + "恢复：把 ignore 换成 allow 再执行一遍。\n"
                + "直接暂停应用（图标变灰打不开）：\n"
                + "pm suspend --user 0 包名\n"
                + "恢复：pm unsuspend --user 0 包名\n"
                + "别对桌面、运营商直播这类系统应用用暂停，弄错了电视会不好用。\n"
                + "· 本软件没有联网权限，数据只存在电视本地，不会往外传任何东西。开源，代码可查。\n"
                + "· 累计数字从开始监控算起，重启电视或点“清零累计”后重新算。";
        TextView tv = text(help, 17, TEXT, false);
        tv.setPadding(dp(6), dp(4), dp(6), dp(20));
        tv.setLineSpacing(0, 1.25f);
        content.addView(tv);
    }

    // ---------------- 刷新 ----------------
    private void refreshDynamic() {
        boolean over = engine.effectiveUpRate > engine.thresholdKb() * 1024.0;
        statusPill.setText(engine.running ? (over ? "● 上行异常" : "● 正常") : "● 已停止");
        statusPill.setTextColor(engine.running ? (over ? RED : GREEN) : MUTED);

        if (tab == 0 && tvUp != null) {
            tvUp.setText(TrafficEngine.fmtRate(engine.upRate));
            tvUp.setTextColor(over ? RED : ACCENT);
            tvDown.setText(TrafficEngine.fmtRate(engine.downRate));
            tvLocal.setText(TrafficEngine.fmtRate(engine.localRate));
            tvPeak.setText("峰值 " + TrafficEngine.fmtRate(engine.peakUpRate)
                    + "    报警线 " + engine.thresholdKb() + ".0 KB/s");
            tvTotal.setText("本次监控累计：上传 " + TrafficEngine.fmtBytes(engine.totalUp)
                    + "，下载 " + TrafficEngine.fmtBytes(engine.totalDown));
            TrafficEngine.AppTraffic top = engine.topApp;
            tvTop.setText(top == null ? "" :
                    "当前上行最高：" + top.name + "  ↑" + TrafficEngine.fmtRate(top.upRate)
                            + "（累计上传 " + TrafficEngine.fmtBytes(top.totalUp) + "）");
        }
        if (tab == 1) {
            List<TrafficEngine.AppTraffic> list = engine.ranking;
            if (list.size() != rankCount) {
                // 数量变了才重建，避免打断遥控器焦点
                View focused = getCurrentFocus();
                if (focused == null || tabButtons.contains(focused)) showTab(1);
            } else {
                for (int i = 0; i < rankRows.size() && i < list.size(); i++) {
                    rankRows.get(i).setText(rankText(i, list.get(i)));
                }
            }
        }
    }

    // ---------------- 小工具 ----------------
    private void refreshOverlay() {
        Intent i = new Intent(this, MonitorService.class);
        i.setAction(MonitorService.ACTION_REFRESH_OVERLAY);
        startService(i);
    }

    private void openOverlaySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)); }
            catch (Exception ignored) { toast("这台盒子没有悬浮窗权限设置页"); }
        }
    }

    private TextView sectionTitle(String s) {
        TextView t = text(s, 20, TEXT, true);
        t.setPadding(dp(4), dp(18), 0, dp(10));
        return t;
    }

    private TextView bigValue(String s) {
        TextView t = text(s, 40, TEXT, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(8), 0, dp(8));
        return t;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    private Button tvButton(String label, int sp) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(sp);
        b.setTextColor(TEXT);
        b.setAllCaps(false);
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(CARD);
        normal.setCornerRadius(dp(14));
        normal.setStroke(dp(1), Color.parseColor("#33465E"));
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(Color.parseColor("#2C4A6B"));
        focused.setCornerRadius(dp(14));
        focused.setStroke(dp(3), ACCENT);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{android.R.attr.state_pressed}, focused);
        states.addState(new int[]{}, normal);
        b.setBackground(states);
        return b;
    }

    private LinearLayout.LayoutParams weightLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.setMargins(dp(5), dp(4), dp(5), dp(4));
        return lp;
    }

    private LinearLayout.LayoutParams blockLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(58));
        lp.setMargins(dp(4), dp(6), dp(4), dp(6));
        return lp;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
