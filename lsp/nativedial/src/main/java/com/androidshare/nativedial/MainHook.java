package com.androidshare.nativedial;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * ALsim 在系统自带拨号器 / 短信里的入口。
 *
 * 设计口径（2026-12-30 用户定的）：
 *  1) **原生按钮一个都不改**。原「通话」键照旧走 ColorOS 自己的 Telecom 路径
 *     （OPPO 通信共享那套要用它），原「发送」键照旧走原生短信。
 *  2) 我们在旁边多放一个「ALsim」按钮：点它才走我们这条 7303 通道，用手机那张卡。
 *  3) 按钮上带信号格，值来自主 APK 写的 /data/local/tmp/as_alsim.signal。
 *
 * 为什么从「Hook 改投」改成「注入按钮」（上一版的教训）：
 *  - 上一版 hook `TelecomManager.placeCall` 把每一次呼出都换掉，等于把原生路径整个占了，
 *    用户要的「原来的按钮走原来的方式」就没了。
 *  - 短信那边 hook `SmsManager.send*` 一个都不命中（ColorOS 先查 SIM 再发），
 *    又去猜 `com.oplus.mms.tool.f` 的 boolean 判定，全是空枪。
 *  注入按钮不碰任何系统调用，最坏情况就是按钮点下去没反应，不会把原生功能弄坏。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "AndroidShareNative";

    private static final String PKG_DIALER = "com.android.contacts";
    private static final String PKG_MMS = "com.android.mms";
    /** 状态栏上那个「AL-sim + 信号格」是画在 SystemUI 里的。 */
    private static final String PKG_SYSUI = "com.android.systemui";

    private static final String TARGET_PKG = "com.androidshare";
    private static final String RECEIVER =
            "com.androidshare.home.telecom.NativeDialReceiver";
    private static final String ACTION_DIAL = "com.androidshare.action.NATIVE_DIAL";
    private static final String ACTION_SMS = "com.androidshare.action.NATIVE_SMS";
    /** SystemUI → App：右侧图标区最左那枚图标的右偏移（px），App 用它挪 AL-sim overlay。 */
    private static final String ACTION_ALSIM_ANCHOR = "com.androidshare.action.ALSIM_ANCHOR";

    /** 总开关：存在即不注入任何东西，退回纯原生。 */
    private static final String OFF_FILE = "/data/local/tmp/as_native_off";

    /** 主 APK 每收到一次 OP_SIGNAL 就写这里，模块只读，不依赖任何 IPC 权限。 */
    private static final String SIGNAL_FILE = "/data/local/tmp/as_alsim.signal";

    private static final String TAG_DIAL_BTN = "as_alsim_dial_btn";
    private static final String TAG_SMS_BTN = "as_alsim_sms_btn";
    /** 联系人详情页「拨号 | 短信」那一排里的第三栏。 */
    private static final String TAG_DETAIL_BTN = "as_alsim_detail_btn";
    /** 通话记录 / 联系人列表每一行右侧那枚（贴着 call_time 左边）。 */
    private static final String TAG_ROW_BTN = "as_alsim_row_btn";
    private static final String TAG_STATUS = "as_alsim_status";

    /**
     * SystemUI 的总开关。
     *
     * 2026-12-30 02:30 实测教训：往 StatusIconContainer 里 addView 会让 SystemUI 在 Compose
     * 的 measure 阶段崩（ColorOS 的状态栏是 Compose 渲染的），连崩 3 次直接把 LSPosed 打进
     * 安全模式、所有模块全停。所以这条改成**默认关闭**：必须手工建 as_sysui_on 才注入，
     * 不建就整段跳过，绝不再碰系统状态栏的布局。
     */
    private static final String SYSUI_OFF_FILE = "/data/local/tmp/as_sysui_off";
    private static final String SYSUI_ON_FILE = "/data/local/tmp/as_sysui_on";

    /** 按钮主色，跟主 App 的 #FF2E6BE6 一致，一眼看得出是同一个东西。 */
    private static final int BRAND = 0xFF2E6BE6;

    /** 状态栏锚点轮询只启一次（SystemUI 里 PhoneStatusBarView 会反复 attach）。 */
    private static volatile boolean statusWatchStarted = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        String pkg = lp.packageName != null ? lp.packageName : lp.processName;
        // 这一行是"模块到底有没有被加载"的唯一可靠证据：logcat 在这两台机器上都读不出来，
        // /proc/<pid>/maps 也因为 InMemoryDexClassLoader 看不到模块 APK，
        // 只有 XposedBridge.log 会落到 /data/adb/lspd/log/modules_*.log，adb 能直接读。
        XposedBridge.log("[nativedial] 已载入 " + pkg + " process=" + lp.processName);
        try {
            if (PKG_DIALER.equals(pkg)) {
                hookResume(lp, true);
            } else if (PKG_MMS.equals(pkg)) {
                hookResume(lp, false);
            } else if (PKG_SYSUI.equals(pkg)) {
                hookStatusBar(lp);
            }
        } catch (Throwable t) {
            Log.e(TAG, "hook " + pkg + " 失败", t);
            XposedBridge.log(t);
        }
    }

    /**
     * 挂 `Activity.onResume` 而不是具体某几个 Activity 类。
     *
     * ColorOS 的类名各版本不一样（`.DialtactsActivityAlias` 只是 manifest 里的别名，
     * 真实类可能在 `com.android.contacts` 或 `com.android.contacts.activities` 下），
     * 按类名 findClass 一旦猜错就整段失效。onResume 是所有界面都会过的关卡，
     * 进去只看类名关键字，不匹配立刻返回，开销就是一次字符串比较。
     */
    private void hookResume(XC_LoadPackage.LoadPackageParam lp, final boolean dialer) {
        Class<?> activity = XposedHelpers.findClass("android.app.Activity", lp.classLoader);
        XposedHelpers.findAndHookMethod(activity, "onResume", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object o = param.thisObject;
                if (!(o instanceof Activity)) {
                    return;
                }
                Activity a = (Activity) o;
                String cn = a.getClass().getName();
                // 诊断用：确认 onResume 真的走到了，以及真实类名是什么（ColorOS 的
                // manifest 别名不等于类名，靠猜类名会整段失效）。
                XposedBridge.log("[nativedial] onResume " + cn);
                if (off()) {
                    return;
                }
                if (dialer) {
                    // 实测真实类名是 `com.customize.contacts.activities.ContactsTabActivity`，
                    // 不是 AOSP 的 DialtactsActivity —— ColorOS 把拨号做成了 tab。
                    // 所以别按名字猜，凡是这个进程里的 contacts/dialer 界面都试一把，
                    // 找不到 dial_btn_panel 自然就什么都不做。
                    String low = cn.toLowerCase();
                    if (!low.contains("contacts") && !low.contains("dialer")) {
                        return;
                    }
                    // 布局变化时补详情页 / 通话记录行（切入 tab、滚动、点开联系人都算）
                    watchLayout(a, TAG_DIAL_BTN, "dial_btn_panel", true);
                    injectAlsim(a, TAG_DIAL_BTN, "dial_btn_panel", true);
                } else {
                    if (!cn.contains("Conversation")) {
                        return;
                    }
                    watchLayout(a, TAG_SMS_BTN, "send_btn_layout", false);
                    injectSmsBtn(a);
                    return;
                }
            }
        });
        XposedBridge.log("[nativedial] onResume 已挂（" + (dialer ? "拨号器" : "短信") + "）");
    }

    // ------------------------------------------------------------ 注入

    /**
     * 详情页、通话记录的 ALsim 不能只靠 onResume 之后那 30 秒的轮询：
     * 用户可能过一会儿才切到「通话记录」tab，或者才点开某个联系人，那时轮询早停了。
     * 于是挂一个全局布局回调，每次布局（切 tab、滚动、进详情页）都试一次注入，
     * 已经注入过的按钮自己会跳过，代价只有几次 findViewById。
     */
    private static final java.util.WeakHashMap<View, android.view.ViewTreeObserver.OnGlobalLayoutListener>
            LAYOUT_WATCH = new java.util.WeakHashMap<>();

    private void watchLayout(final Activity a, final String tag, final String anchorName,
                             final boolean dialer) {
        final View decor;
        try {
            decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
        } catch (Throwable t) {
            return;
        }
        if (decor == null || LAYOUT_WATCH.containsKey(decor)) {
            return;
        }
        android.view.ViewTreeObserver.OnGlobalLayoutListener l =
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        if (off()) {
                            return;
                        }
                        try {
                            if (dialer) {
                                injectOnce(a, tag, anchorName, true);
                                injectExtras(a);
                            } else {
                                injectSmsBtn(a);
                            }
                        } catch (Throwable ignore) {
                        }
                    }
                };
        LAYOUT_WATCH.put(decor, l);
        decor.getViewTreeObserver().addOnGlobalLayoutListener(l);
    }

    private void injectAlsim(final Activity a, final String tag, final String anchorName,
                             final boolean dialer) {
        // 短信那个发送按钮要等用户点进某个会话才出现，而 Fragment 切换不会再走 Activity.onResume，
        // 所以这里不能只"延迟三次"，要一直轮询：每 500ms 试一次，最多 60 次（30 秒）。
        // 拨号盘同理——它比 Activity 的 onResume 晚一拍才布局完。
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            private int tries = 0;

            @Override
            public void run() {
                tries++;
                boolean done = false;
                try {
                    done = injectOnce(a, tag, anchorName, dialer);
                    // 「能拨号的地方都要有 ALsim」：联系人详情页、通话记录每一行
                    // 跟拨号盘不是同一个锚点，每轮顺带补一次（已注入过的会自己跳过）。
                    if (dialer) {
                        injectExtras(a);
                    }
                } catch (Throwable t) {
                    XposedBridge.log("[nativedial] 注入失败：" + t);
                    return;
                }
                if (!done && tries < 60) {
                    try {
                        if (a.getWindow() != null && a.getWindow().getDecorView().isAttachedToWindow()) {
                            h.postDelayed(this, 500);
                        }
                    } catch (Throwable ignore) {
                    }
                }
            }
        }, 300);
    }

    /** @return true 表示已经注入好了（或者本来就在），false 表示锚点还没出来，值得再试。 */
    private boolean injectOnce(Activity a, String tag, String anchorName, boolean dialer) {
        String pkg = a.getPackageName();
        ViewGroup root = (ViewGroup) a.getWindow().getDecorView();
        int id = a.getResources().getIdentifier(anchorName, "id", pkg);
        if (id == 0) {
            XposedBridge.log("[nativedial] 找不到锚点 id " + anchorName);
            return true; // 这个 ROM 上没有这个锚点，再试也没用
        }
        View anchor = a.findViewById(id);
        if (anchor == null || anchor.getWidth() == 0) {
            return false; // 还没布局完，等下一次
        }
        // 按「同一个父容器」去重，而不是全树去重：
        // 通话记录每一行都有自己的拨号块，行行都要有一枚；但同一排绝不能插两枚。
        ViewGroup par = anchor.getParent() instanceof ViewGroup
                ? (ViewGroup) anchor.getParent() : null;
        if (par != null && par.findViewWithTag(tag) != null) {
            return true;
        }
        if (par == null && findByTag(root, tag) != null) {
            return true;
        }

        // 图标做得轻一点：列表行里 4 枚 84dp 蓝块太压人，缩到 72dp、圆角 8、字号 12
        int w = dp(a, 72);
        int hgt = Math.min(Math.max(dp(a, 38), 0), anchor.getHeight() > 0 ? anchor.getHeight() : dp(a, 40));
        TextView btn = new TextView(a);
        btn.setTag(tag);
        btn.setText("ALsim");
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btn.setGravity(Gravity.CENTER);
        btn.setTypeface(null, android.graphics.Typeface.BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BRAND);
        bg.setCornerRadius(dp(a, 8));
        bg.setStroke(dp(a, 2), 0xFF1A4FC4);
        btn.setBackground(bg);
        btn.setElevation(dp(a, 3));

        btn.setOnClickListener(dialer ? dialClick(a) : smsClick(a));

        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);

        // 首选：真正插进锚点所在那一排，跟原生按钮同尺寸、同基线，不靠坐标硬摆。
        if (par instanceof LinearLayout
                && ((LinearLayout) par).getOrientation() == LinearLayout.HORIZONTAL) {
            LinearLayout row = (LinearLayout) par;
            ViewGroup.LayoutParams alp = anchor.getLayoutParams();
            float weight = alp instanceof LinearLayout.LayoutParams
                    ? ((LinearLayout.LayoutParams) alp).weight : 0f;
            int ah = alp != null && alp.height > 0 ? alp.height : ViewGroup.LayoutParams.MATCH_PARENT;
            LinearLayout.LayoutParams t;
            if (weight > 0f) {
                // 联系人详情那种「拨号 | 短信」各占一半的排：给 ALsim 同样的权重，
                // 三栏自然均分，不会再挤在中间贴着拨号键（用户 03:45 红框标的就是这个）。
                t = new LinearLayout.LayoutParams(0, ah, weight);
            } else {
                int aw = w;
                t = new LinearLayout.LayoutParams(aw, Math.min(ah, dp(a, 48)));
            }
            t.gravity = Gravity.CENTER_VERTICAL;
            t.setMarginStart(dp(a, 6));
            t.setMarginEnd(dp(a, 6));
            if (dialer) {
                // 拨号盘：放绿键左边；联系人详情 / 通话记录：排到该排末尾（拨号 · 短信 · ALsim）
                int at = row.indexOfChild(anchor);
                row.addView(btn, weight > 0f ? row.getChildCount() : Math.max(0, at), t);
            } else {
                row.addView(btn, Math.max(0, row.indexOfChild(anchor)), t);
            }
            XposedBridge.log("[nativedial] 注入 " + tag + " 同排 weight=" + weight
                    + " 父=" + row.getClass().getSimpleName());
            return true;
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, hgt);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        if (dialer) {
            // 兜底：父容器不是横向排（有的 ROM 用 ConstraintLayout/FrameLayout 叠），
            // 退回按窗口坐标贴锚点左侧
            lp.leftMargin = Math.max(0, loc[0] - w - dp(a, 10));
            lp.topMargin = loc[1] + (anchor.getHeight() - hgt) / 2;
        } else {
            // 短信：放在「发送」键正上方，不压输入框
            lp.leftMargin = Math.max(0, loc[0] + anchor.getWidth() - w);
            lp.topMargin = Math.max(0, loc[1] - hgt - dp(a, 8));
        }
        root.addView(btn, lp);
        XposedBridge.log("[nativedial] 注入 " + tag + " @" + loc[0] + "," + loc[1]
                + " 锚点=" + anchorName);
        return true;
    }

    /**
     * 短信会话页的 ALsim：插进输入框那一排（附件 | 输入框 | ALsim | 发送），
     * 与发送键同高、贴着它左边，不再像旧版那样靠绝对坐标飘在输入框上方。
     *
     * 实测层级：`message_compose_view_container`(LinearLayout) 里依次是
     * `attach_button_layout`、`compose_message_edit_layout`(权重撑满)、
     * `send_pan_layout`(发送键)。所以插在 send_pan 前、等高即可，输入框自己会让位。
     */
    private boolean injectSmsBtn(Activity a) {
        String pkg = a.getPackageName();
        ViewGroup root;
        try {
            root = (ViewGroup) a.getWindow().getDecorView();
        } catch (Throwable t) {
            return true;
        }
        if (findByTag(root, TAG_SMS_BTN) != null) {
            return true;
        }
        int idPan = a.getResources().getIdentifier("send_pan_layout", "id", pkg);
        if (idPan == 0) {
            return true;
        }
        View sendPan = a.findViewById(idPan);
        if (sendPan == null || sendPan.getHeight() <= 0) {
            return false; // 还没布局出来，等下一次布局回调
        }
        ViewGroup par = sendPan.getParent() instanceof ViewGroup
                ? (ViewGroup) sendPan.getParent() : null;
        if (!(par instanceof LinearLayout)) {
            return true;
        }
        LinearLayout row = (LinearLayout) par;
        TextView btn = makeBtn(a, TAG_SMS_BTN, "ALsim", 12f, 12);
        LinearLayout.LayoutParams t =
                new LinearLayout.LayoutParams(dp(a, 70), sendPan.getHeight());
        t.gravity = Gravity.CENTER_VERTICAL;
        t.setMarginStart(dp(a, 4));
        t.setMarginEnd(dp(a, 4));
        row.addView(btn, row.indexOfChild(sendPan), t);
        btn.setOnClickListener(smsClick(a));
        XposedBridge.log("[nativedial] 注入 as_alsim_sms_btn：输入框那一排、贴发送键左侧");
        return true;
    }


    /**
     * 联系人详情页 + 通话记录每一行：这两处也是「能拨号的地方」，用户 2026-12-30 03:45
     * 明确要求都放 ALsim，并且位置要照系统按钮的排布重新摆。
     *
     * 实测的层级（平板 2944×1840，ColorOS 10）：
     *  - 详情页：`detail_header_bottom_layout`(LinearLayout) 里并排 `layout_call`(拨号)
     *    和 `layout_sms`(短信)，两个按钮各占一半。所以我们插**第三栏**、同样 weight=1，
     *    三等分；旧版给的是固定 72dp，才会在红框那处挤在中间压住「拨号」两个字。
     *  - 通话记录每一行是 `primary_action_view`(RelativeLayout)，右侧依次是
     *    `call_time` 和 `secondary_action_icon`。ALsim 钉在「时间列左边」的同一横向位置
     *    （按右端预留宽度算，不随「03:56 / 昨天」的文本宽窄浮动），垂直居中，
     *    既不压号码也不压时间，各行按钮还能对齐成一列。
     */
    private void injectExtras(final Activity a) {
        String pkg = a.getPackageName();
        ViewGroup root;
        try {
            root = (ViewGroup) a.getWindow().getDecorView();
        } catch (Throwable t) {
            return;
        }

        // ---------------- 详情页：拨号 | ALsim | 短信
        try {
            int idCall = a.getResources().getIdentifier("layout_call", "id", pkg);
            if (idCall != 0) {
                View call = a.findViewById(idCall);
                ViewGroup par = call != null && call.getParent() instanceof ViewGroup
                        ? (ViewGroup) call.getParent() : null;
                if (call != null && par instanceof LinearLayout && call.getWidth() > 0
                        && par.findViewWithTag(TAG_DETAIL_BTN) == null) {
                    LinearLayout row = (LinearLayout) par;
                    TextView btn = makeBtn(a, TAG_DETAIL_BTN, "ALsim", 14f, 10);
                    LinearLayout.LayoutParams ref = call.getLayoutParams()
                            instanceof LinearLayout.LayoutParams
                            ? (LinearLayout.LayoutParams) call.getLayoutParams() : null;
                    int hgt = call.getHeight() > 0 ? call.getHeight() : dp(a, 44);
                    LinearLayout.LayoutParams t = new LinearLayout.LayoutParams(0, hgt, 1f);
                    t.gravity = Gravity.CENTER_VERTICAL;
                    t.setMarginStart(dp(a, 9));
                    t.setMarginEnd(dp(a, 9));
                    int at = Math.min(row.getChildCount(), row.indexOfChild(call) + 1);
                    row.addView(btn, at, t);
                    btn.setOnClickListener(dialClickUi(a));
                    XposedBridge.log("[nativedial] 注入详情页 ALsim（拨号 | ALsim | 短信 三等分）");
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("[nativedial] 详情页注入失败：" + t);
        }

        // ---------------- 通话记录 / 联系人列表每一行
        try {
            int idRow = a.getResources().getIdentifier("primary_action_view", "id", pkg);
            int idTime = a.getResources().getIdentifier("call_time", "id", pkg);
            if (idRow != 0) {
                ArrayList<View> rows = new ArrayList<>();
                collectById(root, idRow, rows);
                for (View row : rows) {
                    if (!(row instanceof ViewGroup) || row.getWidth() <= 0) {
                        continue;
                    }
                    ViewGroup rl = (ViewGroup) row;
                    if (rl.findViewWithTag(TAG_ROW_BTN) != null) {
                        continue;
                    }
                    String num = numberInRow(rl);
                    if (num.length() < 3) {
                        continue; // 这一行没有号码（比如分组标题），不加
                    }
                    TextView btn = makeBtn(a, TAG_ROW_BTN, "ALsim", 12f, 8);
                    RelativeLayout.LayoutParams t =
                            new RelativeLayout.LayoutParams(dp(a, 58), dp(a, 36));
                    t.addRule(RelativeLayout.CENTER_VERTICAL);
                    View time = idTime != 0 ? rl.findViewById(idTime) : null;
                    if (time != null) {
                        // 对齐成一列：钉在「时间列左边」的同一个横向位置，不跟着
                        // 「03:56」「昨天」的文本宽度左右浮动（用户原话：加了要对齐）。
                        t.addRule(RelativeLayout.ALIGN_PARENT_START);
                        int rowW = rl.getWidth();
                        // 从行右端往里预留：行右留白 + i 图标 + 时间 + 间距 + 按钮
                        int secW = 0;
                        int edge = 0;
                        int idSec = a.getResources().getIdentifier(
                                "secondary_action_icon", "id", pkg);
                        if (idSec != 0) {
                            View sec = rl.findViewById(idSec);
                            if (sec != null && sec.getWidth() > 0) {
                                secW = sec.getWidth();
                                edge = Math.max(0, rowW - sec.getRight());
                            }
                        }
                        int tw = Math.max(time.getWidth(), dp(a, 35));
                        int gap = dp(a, 8);
                        int reserve = edge + secW + tw + gap + dp(a, 58);
                        t.setMarginStart(Math.max(dp(a, 100), rowW - reserve));
                    } else {
                        t.addRule(RelativeLayout.ALIGN_PARENT_END);
                        t.setMarginEnd(dp(a, 100));
                    }
                    rl.addView(btn, t);
                    btn.setOnClickListener(dialClickNumber(a, num));
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("[nativedial] 通话记录注入失败：" + t);
        }
    }

    /** 统一按钮样式：品牌色胶囊 + 2dp 描边 + 粗体白字，跟拨号盘那枚是同一个样子。 */
    private TextView makeBtn(Activity a, String tag, String text, float sp, int radiusDp) {
        TextView btn = new TextView(a);
        btn.setTag(tag);
        btn.setText(text);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        btn.setGravity(Gravity.CENTER);
        btn.setTypeface(null, android.graphics.Typeface.BOLD);
        btn.setIncludeFontPadding(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BRAND);
        bg.setCornerRadius(dp(a, radiusDp));
        bg.setStroke(dp(a, 2), 0xFF1A4FC4);
        btn.setBackground(bg);
        btn.setElevation(dp(a, 3));
        return btn;
    }

    /** 行里那一串号码（`number` TextView，例如「183 1447 3503」）。 */
    private String numberInRow(ViewGroup row) {
        try {
            int id = row.getResources().getIdentifier("number", "id",
                    row.getContext().getPackageName());
            if (id != 0) {
                View v = row.findViewById(id);
                if (v instanceof TextView) {
                    String s = clean(((TextView) v).getText().toString());
                    if (s.length() >= 3 && s.length() <= 20) {
                        return s;
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return "";
    }

    /** 详情页那种「号码写在页面里、不在输入框」的场景：点的时候从界面捞。 */
    private View.OnClickListener dialClickUi(final Activity a) {
        return new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String number = numberFromUi(a);
                if (number == null || number.length() < 3) {
                    tip(a, "这一页没读到号码，去拨号盘用 ALsim");
                    return;
                }
                send(a, ACTION_DIAL, number, null);
                tip(a, "ALsim 正在用手机的卡呼叫 " + number);
                XposedBridge.log("[nativedial] ALsim 呼出（详情页）→ " + mask(number));
            }
        };
    }

    /** 通话记录行：号码注入时就绑好，点哪行呼哪行，不受滚动影响。 */
    private View.OnClickListener dialClickNumber(final Activity a, final String number) {
        return new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                send(a, ACTION_DIAL, number, null);
                tip(a, "ALsim 正在用手机的卡呼叫 " + number);
                XposedBridge.log("[nativedial] ALsim 呼出（记录行）→ " + mask(number));
            }
        };
    }

    /**
     * 递归找已经注入过的按钮。
     *
     * 拨号那个按钮现在是插进"绿键那一排"里的，不再是 DecorView 的直接子 View；
     * 只查一层会认不出来，屏幕上就会叠出第二个、第三个 ALsim。
     */
    private View findByTag(ViewGroup root, String tag) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if (tag.equals(c.getTag())) {
                return c;
            }
            if (c instanceof ViewGroup) {
                View got = findByTag((ViewGroup) c, tag);
                if (got != null) {
                    return got;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 点击

    private View.OnClickListener dialClick(final Activity a) {
        return new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String number = digitsOf(a);
                if (number == null || number.length() < 3) {
                    tip(a, "先输入号码，再点 ALsim");
                    return;
                }
                send(a, ACTION_DIAL, number, null);
                tip(a, "ALsim 正在用手机的卡呼叫 " + number);
                XposedBridge.log("[nativedial] ALsim 呼出 → " + mask(number));
            }
        };
    }

    private View.OnClickListener smsClick(final Activity a) {
        return new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String dest = recipientsOf(a);
                if (dest == null || dest.isEmpty()) {
                    dest = numberFromUi(a);
                    if (!dest.isEmpty()) {
                        XposedBridge.log("[nativedial] 号码改从界面取：" + mask(dest));
                    }
                }
                String body = textOf(a, "compose_message_text");
                if (dest == null || dest.isEmpty()) {
                    tip(a, "没取到会话号码，请用原生发送");
                    return;
                }
                if (body == null || body.trim().isEmpty()) {
                    tip(a, "内容为空，先写点字再点 ALsim");
                    return;
                }
                send(a, ACTION_SMS, dest, body);
                tip(a, "ALsim 正在用手机的卡发送（" + body.length() + " 字）");
                XposedBridge.log("[nativedial] ALsim 短信 → " + mask(dest)
                        + " " + body.length() + " 字");
            }
        };
    }

    /**
     * 从当前界面把收件人号码捞出来。
     *
     * ColorOS 的会话页不是 Bugle 那套（`mConversation` 根本不存在，03:45 实测点 ALsim
     * 只弹「没取到会话号码」），但标题下面那行一定写着号码，比如「183 1447 3503 云南昆明」。
     * 所以做三层兜底：Intent 里的 address → 全树 TextView 文本里按号码形态挑。
     */
    private String numberFromUi(Activity a) {
        try {
            Intent it = a.getIntent();
            if (it != null) {
                for (String k : new String[]{"address", "number", "phone", "recipient"}) {
                    String v = it.getStringExtra(k);
                    if (v != null) {
                        String d = clean(v);
                        if (d.length() >= 5) {
                            return d;
                        }
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        ArrayList<String> texts = new ArrayList<>();
        try {
            collectTexts((ViewGroup) a.getWindow().getDecorView(), texts);
        } catch (Throwable ignore) {
        }
        // 第一轮只认手机号（允许 3-4-4 的空格/横线分组），时间、电量这些不可能命中
        java.util.regex.Pattern mob =
                java.util.regex.Pattern.compile("(?:\\+?86)?1[3-9]\\d[\\s-]?\\d{4}[\\s-]?\\d{4}");
        for (String t : texts) {
            if (t == null) {
                continue;
            }
            java.util.regex.Matcher m = mob.matcher(t);
            if (m.find()) {
                String d = clean(m.group());
                if (d.startsWith("86") && d.length() > 11) {
                    d = d.substring(2);
                }
                return d;
            }
        }
        // 第二轮：整段文本本身就是一个号码。ColorOS 短信会话标题区第二行只写「10086」
        // 这种短号（实测 [852,148][2574,186]），11 位手机号正则抓不到，所以这里放宽到
        // 5–20 位纯数字；要求去掉空格/横线后**整段**全是数字，时间（03:59）、
        // 日期（2026/12/30）、电量（88%）这些都不会误命中。
        for (String t : texts) {
            if (t == null) {
                continue;
            }
            String d = clean(t);
            if (d.length() < 5 || d.length() > 20) {
                continue;
            }
            boolean allDigits = true;
            for (int i = 0; i < d.length(); i++) {
                if (!Character.isDigit(d.charAt(i))) {
                    allDigits = false;
                    break;
                }
            }
            if (allDigits) {
                return d;
            }
        }
        return "";
    }

    private static void collectTexts(ViewGroup root, ArrayList<String> out) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if (c instanceof TextView && c.getVisibility() == View.VISIBLE) {
                CharSequence t = ((TextView) c).getText();
                if (t != null && t.length() > 0 && t.length() <= 32) {
                    out.add(t.toString());
                }
            }
            if (c instanceof ViewGroup) {
                collectTexts((ViewGroup) c, out);
            }
        }
    }

    private void send(Context ctx, String action, String number, String body) {
        Intent i = new Intent(action)
                .setClassName(TARGET_PKG, RECEIVER)
                .putExtra("number", number)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        if (body != null) {
            i.putExtra("body", body);
        }
        ctx.sendBroadcast(i);
    }

    /** 拨号盘里的号码框：ColorOS 是 `normal_input`（EditText），取不到再全树找一个像号码的。 */
    private String digitsOf(Activity a) {
        String s = textOf(a, "normal_input");
        if (s != null && !s.isEmpty()) {
            return clean(s);
        }
        return "";
    }

    private String textOf(Activity a, String idName) {
        int id = a.getResources().getIdentifier(idName, "id", a.getPackageName());
        if (id == 0) {
            return "";
        }
        View v = a.findViewById(id);
        if (v instanceof EditText) {
            return ((EditText) v).getText().toString();
        }
        if (v instanceof TextView) {
            return ((TextView) v).getText().toString();
        }
        return "";
    }

    private static String clean(String s) {
        return s.replace(" ", "").replace("-", "").trim();
    }

    /**
     * 短信会话的收件人。
     *
     * 会话界面不会把号码显示在输入区（标题只写「中国移动」），只能从会话对象上取。
     * Bugle 系的 ConversationActivity 持有 `mConversation`，其 `getRecipients()`
     * 返回一组 RecipientEntry，取 number/destination 即可。字段名各版本可能不同，
     * 所以这里按候选名逐个试，全失败就返回空串让用户走原生。
     */
    private String recipientsOf(Activity a) {
        Object conv = fieldOf(a.getClass(), a, new String[]{"mConversation", "conversation"});
        if (conv == null) {
            XposedBridge.log("[nativedial] 没拿到 mConversation");
            return "";
        }
        for (String mn : new String[]{"getRecipients", "getRecipientIds", "getRecipientsIds"}) {
            try {
                Method m = conv.getClass().getMethod(mn);
                Object r = m.invoke(conv);
                if (r instanceof List) {
                    StringBuilder sb = new StringBuilder();
                    for (Object e : (List<?>) r) {
                        String n = numberFrom(e);
                        if (n != null && !n.isEmpty()) {
                            if (sb.length() > 0) {
                                sb.append(',');
                            }
                            sb.append(n);
                        }
                    }
                    if (sb.length() > 0) {
                        return sb.toString();
                    }
                } else if (r instanceof String && ((String) r).length() > 0) {
                    return (String) r;
                }
            } catch (Throwable ignore) {
            }
        }
        XposedBridge.log("[nativedial] 收件人取不到（类=" + conv.getClass().getName() + "）");
        return "";
    }

    private static String numberFrom(Object e) {
        if (e == null) {
            return null;
        }
        if (e instanceof String) {
            return (String) e;
        }
        for (String mn : new String[]{"getNumber", "getDestination", "getNormalizedDestination",
                "getAddress", "getDisplayDestination"}) {
            try {
                Method m = e.getClass().getMethod(mn);
                Object v = m.invoke(e);
                if (v instanceof String && ((String) v).length() > 0) {
                    return (String) v;
                }
            } catch (Throwable ignore) {
            }
        }
        for (String fn : new String[]{"mNumber", "mDestination", "mAddress"}) {
            Object v = fieldOf(e.getClass(), e, new String[]{fn});
            if (v instanceof String && ((String) v).length() > 0) {
                return (String) v;
            }
        }
        return null;
    }

    private static Object fieldOf(Class<?> c, Object obj, String[] names) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            for (String n : names) {
                try {
                    Field f = k.getDeclaredField(n);
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v != null) {
                        return v;
                    }
                } catch (Throwable ignore) {
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 状态栏

    /**
     * 状态栏上那条「AL-sim + 4 格信号柱」。
     *
     * 挂 PhoneStatusBarView.onAttachedToWindow，往状态栏根 FrameLayout 里 addView。
     * 位置摆在时间右边 150dp —— 右侧全是系统图标（蓝牙/网速/电池/信号），塞不进去。
     * 全 try/catch，而且有 SYSUI_OFF_FILE 应急开关，注入失败也只能坏这一条，不动 SystemUI 主逻辑。
     */
    private void hookStatusBar(XC_LoadPackage.LoadPackageParam lp) {
        // 现在这段只读坐标 + 发广播，不碰布局，所以默认开；真出事就建 as_sysui_off。
        if (new File(SYSUI_OFF_FILE).exists()) {
            XposedBridge.log("[nativedial] 状态栏：as_sysui_off 存在，跳过");
            return;
        }
        String cn = "com.android.systemui.statusbar.phone.PhoneStatusBarView";
        Class<?> c;
        try {
            c = XposedHelpers.findClass(cn, lp.classLoader);
        } catch (Throwable t) {
            XposedBridge.log("[nativedial] 找不到 " + cn + "：" + t);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(c, "onAttachedToWindow", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (new File(SYSUI_OFF_FILE).exists()) {
                        return;
                    }
                    if (!(p.thisObject instanceof ViewGroup)) {
                        return;
                    }
                    try {
                        attachStatus((ViewGroup) p.thisObject);
                    } catch (Throwable t) {
                        XposedBridge.log("[nativedial] 状态栏注入失败 " + t);
                    }
                }
            });
            XposedBridge.log("[nativedial] 状态栏 hook 就绪");
        } catch (Throwable t) {
            XposedBridge.log("[nativedial] 状态栏 hook 没挂上 " + t);
        }

        // 兜底通道：PhoneStatusBarView 的 onAttachedToWindow 一轮 UI 只走一次，模块往往
        // 比它晚挂上，等不到回调。图标自己的 onLayout 每次状态栏刷新都走，parent 就是
        // statusIcons，用它拿锚点最稳；蓝牙开/关、网速图标出现都会顺带重排一次。
        try {
            Class<?> ic = null;
            try {
                ic = XposedHelpers.findClass(
                        "com.android.systemui.statusbar.StatusBarIconView", lp.classLoader);
            } catch (Throwable nf) {
                XposedBridge.log("[nativedial] 类不在：" + nf);
            }
            if (ic == null) {
                XposedBridge.log("[nativedial] 没找到 StatusBarIconView，只靠状态栏轮询");
                return;
            }
            XposedHelpers.findAndHookMethod(ic, "onLayout",
                    boolean.class, int.class, int.class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (new File(SYSUI_OFF_FILE).exists()) {
                                return;
                            }
                            try {
                                View v = (View) p.thisObject;
                                if (v.getParent() instanceof ViewGroup) {
                                    reportAnchor(v.getContext(), (ViewGroup) v.getParent());
                                }
                            } catch (Throwable ignore) {
                            }
                        }
                    });
            XposedBridge.log("[nativedial] 图标 onLayout hook 就绪");
        } catch (Throwable t) {
            XposedBridge.log("[nativedial] 图标 hook 没挂上 " + t);
        }
    }

    /**
     * 状态栏右侧那一小枚 AL-sim（在蓝牙图标前面）。
     *
     * 做法：找到 statusIcons 这个图标容器（系统所有小图标都排在里面），把自己的小图标
     * 插到第 0 位 —— 这样它自动排在蓝牙、网速、电池、信号之前，不用手算边距，
     * 屏幕旋转/图标增减也不会错位。找不到容器才退到状态栏根布局右上角。
     * 尺寸只有 8sp 文字 + 4 根小柱，跟蓝牙图标一个量级；未连接（信号文件不存在）就 GONE。
     */
    private void attachStatus(final ViewGroup bar) {
        if (statusWatchStarted) {
            return;
        }
        final Context ctx = bar.getContext();
        if (ctx == null) {
            return;
        }
        statusWatchStarted = true;
        // 只读位置、发广播，绝不往 SystemUI 布局里塞 View —— 02:30 那次 addView 把
        // SystemUI 的 Compose measure 弄崩、LSPosed 直接进安全模式，这条路彻底封了。
        // 真正的图标由 App 侧的 overlay 小窗画（StatusIconWindow），这里只负责告诉它
        // "右侧图标区最左边那枚图标的屏幕 x 是多少"，overlay 就永远贴着蓝牙。
        final Handler h = new Handler(Looper.getMainLooper());
        final int[] last = { -1 };
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!bar.isAttachedToWindow()) {
                    h.postDelayed(this, 2000);
                    return;
                }
                try {
                    int dx = anchorDx(ctx, bar);
                    if (dx > 0 && Math.abs(dx - last[0]) > dp(ctx, 1)) {
                        last[0] = dx;
                        Intent it = new Intent(ACTION_ALSIM_ANCHOR);
                        it.setPackage("com.androidshare");
                        it.putExtra("dx", dx);
                        ctx.sendBroadcast(it);
                    }
                } catch (Throwable t) {
                    XposedBridge.log("[nativedial] 取状态栏锚点失败 " + t);
                }
                h.postDelayed(this, 700);
            }
        }, 800);
        XposedBridge.log("[nativedial] 状态栏锚点广播已启动");
    }

    /**
     * 算「右侧图标区最左那枚图标」离屏幕右边的距离（px）。
     *
     * 优先找蓝牙（用户要求贴在蓝牙前面，蓝牙开/关、图标增减都会变），找不到蓝牙就用
     * 整个图标区最左边的那个 —— 也就是网速/信号那一枚，效果一样是紧贴图标排。
     * 只在 statusIcons 容器里扫子 View 的坐标，不改布局、不 addView。
     */
    private static int anchorDx(Context ctx, ViewGroup bar) {
        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        ViewGroup host = rightIconContainer(ctx, bar, screenW);
        if (host == null) {
            return -1;
        }
        return scanAnchor(ctx, host);
    }

    /** 在图标容器里量出「该贴哪儿」：蓝牙优先，其次整排最左那枚。 */
    private static int scanAnchor(Context ctx, ViewGroup host) {
        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int bluetooth = -1;
        int leftMost = -1;
        int[] loc = new int[2];
        for (int i = 0; i < host.getChildCount(); i++) {
            View c = host.getChildAt(i);
            if (c == null || c.getVisibility() != View.VISIBLE || c.getWidth() <= 0) {
                continue;
            }
            c.getLocationOnScreen(loc);
            int x1 = loc[0];
            if (x1 <= 0 || x1 >= screenW) {
                continue;
            }
            CharSequence d = c.getContentDescription();
            String s = d == null ? "" : d.toString();
            if (s.contains("蓝牙") || s.toLowerCase().contains("bluetooth")) {
                if (bluetooth < 0 || x1 < bluetooth) {
                    bluetooth = x1;
                }
            }
            if (leftMost < 0 || x1 < leftMost) {
                leftMost = x1;
            }
        }
        int anchor = bluetooth > 0 ? bluetooth : leftMost;
        if (anchor <= 0) {
            return -1;
        }
        int dx = screenW - anchor + dp(ctx, 3);
        // 半个屏幕以外说明拿到的是左侧容器（时钟/通知那一组），丢掉
        return dx < screenW / 2 ? dx : -1;
    }

    /** 最后一次广播出去的锚点，避免每帧重复发。 */
    private static volatile long lastAnchorAt = 0L;
    private static volatile int lastAnchorPx = -1;

    /** 从任意一个图标容器入口上报（节流 500ms、变化超 1dp 才发）。 */
    private static void reportAnchor(Context ctx, ViewGroup host) {
        if (ctx == null || host == null) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastAnchorAt < 500) {
            return;
        }
        lastAnchorAt = now;
        int dx;
        try {
            dx = scanAnchor(ctx, host);
        } catch (Throwable t) {
            return;
        }
        if (dx <= 0 || Math.abs(dx - lastAnchorPx) <= dp(ctx, 1)) {
            return;
        }
        lastAnchorPx = dx;
        Intent it = new Intent(ACTION_ALSIM_ANCHOR);
        it.setPackage("com.androidshare");
        it.putExtra("dx", dx);
        ctx.sendBroadcast(it);
    }

    /** 状态栏里可能不止一个 statusIcons（左/右两组），取最靠右那组。 */
    private static ViewGroup rightIconContainer(Context ctx, ViewGroup bar, int screenW) {
        int id = ctx.getResources().getIdentifier("statusIcons", "id", PKG_SYSUI);
        if (id == 0) {
            return null;
        }
        ArrayList<View> hits = new ArrayList<>();
        collectById(bar, id, hits);
        ViewGroup best = null;
        int bestX = -1;
        int[] loc = new int[2];
        for (View v : hits) {
            if (!(v instanceof ViewGroup) || v.getVisibility() != View.VISIBLE) {
                continue;
            }
            v.getLocationOnScreen(loc);
            if (loc[0] > bestX) {
                bestX = loc[0];
                best = (ViewGroup) v;
            }
        }
        if (best != null) {
            return best;
        }
        return bar;
    }

    private static void collectById(ViewGroup root, int id, ArrayList<View> out) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if (c == null) {
                continue;
            }
            if (c.getId() == id) {
                out.add(c);
            }
            if (c instanceof ViewGroup) {
                collectById((ViewGroup) c, id, out);
            }
        }
    }

    // attachStatusOld 已删除：那是 02:30 往 SystemUI 布局 addView 的方案，会让 Compose
    // measure 崩、LSPosed 进安全模式。别再写回来，定位交给 App 侧 overlay + 锚点广播。

    /** 取系统状态栏图标的前景色（就是蓝牙图标那个颜色）；取不到就按深/浅主题给黑或白。 */
    private static int statusIconColor(Context ctx, ViewGroup host) {
        if (host != null) {
            for (int i = 0; i < host.getChildCount(); i++) {
                View c = host.getChildAt(i);
                if (c instanceof ImageView) {
                    ColorStateList csl = ((ImageView) c).getImageTintList();
                    if (csl != null) {
                        int cc = csl.getDefaultColor();
                        if ((cc >>> 24) != 0) {
                            return cc;
                        }
                    }
                }
            }
        }
        boolean night = (ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        return night ? 0xFFFFFFFF : 0xFF202124;
    }

    // ------------------------------------------------------------ 信号格

    /** 文件格式：`level|carrier|dBm`，level 0~4。取不到返回 -1。 */
    private static int readLevel() {
        File f = new File(SIGNAL_FILE);
        if (!f.exists()) {
            return -1;
        }
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader(f));
            String line = br.readLine();
            if (line == null || line.isEmpty()) {
                return -1;
            }
            int lv = Integer.parseInt(line.split("\\|")[0].trim());
            if (lv < 0) {
                return -1;
            }
            return Math.min(lv, 4);
        } catch (Throwable t) {
            return -1;
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 按钮上那串「▁▂▃▄▅」；没信号返回 null（按钮只显示 ALsim）。 */
    private static String readSignal() {
        int lv = readLevel();
        if (lv < 0) {
            return null;
        }
        String[] glyph = {"▁", "▂", "▃", "▄", "▅"};
        StringBuilder bars = new StringBuilder();
        for (int i = 0; i <= lv; i++) {
            bars.append(glyph[i]);
        }
        return bars.toString();
    }

    // ------------------------------------------------------------ 工具

    private static boolean off() {
        return new File(OFF_FILE).exists();
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    private void tip(Context c, String s) {
        try {
            Toast.makeText(c, s, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignore) {
        }
    }

    /** 日志里不留完整号码/号码尾号太多位，仓库是公开的。 */
    private static String mask(String n) {
        if (n == null || n.length() <= 4) {
            return "****";
        }
        return "***" + n.substring(n.length() - 2);
    }
}
