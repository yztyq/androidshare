package com.androidshare.nativedial;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;

import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 把系统自带拨号器 / 短信应用的呼出、发送截下来，改投到「安卓互联」的通道。
 *
 * 为什么不靠 PhoneAccount 让 Telecom 自己选我们的账号（2026-12-29 实测结论）：
 * 平板侧确实注册出了 `Capabilities: SimSub` 的账号，`TelecomManager.placeCall`
 * 也带上了 `EXTRA_PHONE_ACCOUNT_HANDLE`，但 ColorOS 的 Telecom 最后仍然把
 * `SET_CONNECTING` 打到 `com.android.phone/...TelephonyConnectionService`——
 * 指定的账号被服务端改投回真实 SIM。也就是说这条路在服务端就被掐了，
 * 只能在调用方（自带应用进程）把这次呼出整个换掉。
 *
 * 换掉之后不再经过 Telecom：广播给 com.androidshare，由它把 OP_DIAL 发到手机，
 * 手机用自己那张真卡拨号。平板界面上看到的是我们的通话界面（AndroidShare 自己起）。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "AndroidShareNative";

    private static final String PKG_DIALER = "com.android.contacts";
    private static final String PKG_MMS = "com.android.mms";

    private static final String TARGET_PKG = "com.androidshare";
    private static final String DIAL_RECEIVER =
            "com.androidshare.home.telecom.NativeDialReceiver";
    private static final String ACTION_DIAL = "com.androidshare.action.NATIVE_DIAL";
    private static final String ACTION_SMS = "com.androidshare.action.NATIVE_SMS";

    /**
     * 总开关文件：存在即完全不拦截，退回原生行为。
     * 用文件而不是 SharedPreferences，是因为要从另一个 uid 的进程里读，
     * `/data/local/tmp` 是两边都能读到的少数位置（adb shell 随手可改）。
     */
    private static final String OFF_FILE = "/data/local/tmp/as_native_off";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        String pkg = lp.packageName != null ? lp.packageName : lp.processName;
        // 这一行是"模块到底有没有被加载"的唯一可靠证据：
        // logcat 在红魔/这台平板上都读不出来，/proc/<pid>/maps 也因为
        // InMemoryDexClassLoader 看不到模块 APK，只有 XposedBridge.log 会落到
        // /data/adb/lspd/log/modules_*.log，adb 能直接读。
        XposedBridge.log("[nativedial] 已载入 " + pkg + " process=" + lp.processName);
        try {
            if (PKG_DIALER.equals(pkg)) {
                hookDialer(lp);
            } else if (PKG_MMS.equals(pkg)) {
                hookSms(lp);
                hookSim(lp);
                hookDialog(lp);
                hookOplusMms(lp);
                hookOplusNoSimDialog(lp);
                hookMmsSendChain(lp);
            }
        } catch (Throwable t) {
            Log.e(TAG, "hook " + pkg + " 失败", t);
            XposedBridge.log(t);
        }
    }

    // ---------------------------------------------------------------- 拨号

    private void hookDialer(XC_LoadPackage.LoadPackageParam lp) {
        // 拨号器点「呼叫」最终都会落到 TelecomManager.placeCall：
        // 中间可能经过 TelecomUtil 之类的封装，但终点只有这一个，hook 终点最省事。
        Class<?> tm = XposedHelpers.findClass("android.telecom.TelecomManager", lp.classLoader);
        XposedHelpers.findAndHookMethod(tm, "placeCall", Uri.class, android.os.Bundle.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (off()) {
                            return;
                        }
                        Uri uri = param.args[0] instanceof Uri ? (Uri) param.args[0] : null;
                        if (uri == null || !"tel".equals(uri.getScheme())) {
                            return;
                        }
                        String number = uri.getSchemeSpecificPart();
                        if (number == null || number.isEmpty() || isEmergency(number)) {
                            // 紧急号码必须走本机：这条通道依赖对端在线，不能拿来报警
                            return;
                        }
                        Context ctx = param.thisObject instanceof Context
                                ? (Context) param.thisObject : app();
                        if (ctx == null) {
                            Log.w(TAG, "拿不到 Context，放行原生拨号");
                            return;
                        }
                        Intent i = new Intent(ACTION_DIAL)
                                .setClassName(TARGET_PKG, DIAL_RECEIVER)
                                .putExtra("number", number)
                                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
                        ctx.sendBroadcast(i);
                        // 返回值是 void：置结果就等于"这个方法什么也没干"
                        param.setResult(null);
                        Log.i(TAG, "placeCall 已改投安卓互联 → " + number);
                    }
                });
        Log.i(TAG, "拨号器 hook 就绪");
    }

    private static boolean isEmergency(String number) {
        String n = number.replace(" ", "");
        return "110".equals(n) || "119".equals(n) || "120".equals(n) || "122".equals(n)
                || "112".equals(n) || "911".equals(n) || "999".equals(n);
    }

    // ---------------------------------------------------------------- 短信

    private void hookSms(XC_LoadPackage.LoadPackageParam lp) {
        // 2026-12-29 23:20 实测：精确 hook sendTextMessage 的 6 个已知重载之后，
        // 在自带短信里点「发送信息」，一个都没命中，手机侧短信库也没有新条目。
        // 说明 ColorOS 的短信应用根本不走这几个公共方法（可能走 @SystemApi 变体、
        // 走 SmsManagerEx、或干脆直接 ISms.aas 的 IPC）。
        // 与其一个个猜签名，不如把短信类里所有 send* 方法全挂上：
        // 谁被调用就先打日志，凡是文本类发送就改投，一次实验就能定性。
        String[] candidates = {
                "android.telephony.SmsManager",
                "android.telephony.SmsManagerEx",
                "com.oplus.telephony.SmsManagerEx",
        };
        int total = 0;
        for (String cn : candidates) {
            Class<?> c;
            try {
                c = XposedHelpers.findClass(cn, lp.classLoader);
            } catch (Throwable t) {
                continue; // 这个 ROM 上没有这个类，正常
            }
            int n = 0;
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                final String mn = m.getName();
                if (!mn.startsWith("send")) {
                    continue;
                }
                try {
                    hookByTypes(c, m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (off()) {
                                return;
                            }
                            XposedBridge.log("[nativedial] 命中 " + mn + " → " + describe(param.args));
                            // 文本类才改投；数据短信（sendDataMessage）保持原样，
                            // 否则会把彩信/OTA 之类的东西也一并吞掉。
                            if (mn.contains("TextMessage") || mn.contains("Multipart")) {
                                String dest = param.args.length > 0 && param.args[0] instanceof String
                                        ? (String) param.args[0] : null;
                                forward(dest, pickText(param.args), param);
                            }
                        }
                    });
                    n++;
                } catch (Throwable ignore) {
                    // 个别方法是 final/native，挂不上就算了
                }
            }
            total += n;
            XposedBridge.log("[nativedial] " + cn + " 挂上 " + n + " 个 send* 方法");
        }
        Log.i(TAG, "短信 hook 就绪，共 " + total + " 个入口");
        XposedBridge.log("[nativedial] 短信 hook 就绪，共 " + total + " 个入口");
    }

    /**
     * 按反射拿到的参数类型去挂方法。
     *
     * 为什么不用 XposedBridge.hookMethod(Method, hook)：本工程只依赖自带的
     * `lsp:xposed-api-stub`（离线，gradle 缓存里没有真实 libxposed jar），
     * 那个 stub 只声明了 log()，hookMethod 编译期就不存在。findAndHookMethod
     * 接受「参数类型数组 + 回调」，正好能从 Method 反推出来。
     */
    private static void hookByTypes(Class<?> c, java.lang.reflect.Method m, XC_MethodHook cb) {
        Class<?>[] pt = m.getParameterTypes();
        Object[] args = new Object[pt.length + 1];
        System.arraycopy(pt, 0, args, 0, pt.length);
        args[pt.length] = cb;
        XposedHelpers.findAndHookMethod(c, m.getName(), args);
    }

    /** 把参数摊平成一串，只用于日志定性：谁被调、第一个参数是不是号码。 */
    private static String describe(Object[] args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            Object a = args[i];
            if (a == null) {
                sb.append("null");
            } else if (a instanceof String) {
                String s = (String) a;
                sb.append('"').append(s.length() > 24 ? s.substring(0, 24) + "…" : s).append('"');
            } else if (a instanceof byte[]) {
                sb.append("byte[").append(((byte[]) a).length).append(']');
            } else if (a instanceof List) {
                sb.append("List(").append(((List<?>) a).size()).append(')');
            } else {
                sb.append(a.getClass().getSimpleName());
            }
        }
        return sb.toString();
    }

    /**
     * 从参数里挑出短信正文。
     *
     * 不同重载的正文位置不一样（有 String、有 byte[]、长短信是 ArrayList<String>），
     * 这里按"第一个像正文的东西"取：跳过第 0 个（收信人）和看起来像服务中心号码的项。
     */
    private static String pickText(Object[] args) {
        for (int i = 1; i < args.length; i++) {
            Object a = args[i];
            if (a instanceof String) {
                String s = (String) a;
                if (!s.isEmpty()) {
                    return s;
                }
            } else if (a instanceof byte[]) {
                try {
                    return new String((byte[]) a, "UTF-8");
                } catch (Throwable ignore) {
                }
            } else if (a instanceof List) {
                StringBuilder sb = new StringBuilder();
                for (Object p : (List<?>) a) {
                    if (p instanceof String) {
                        sb.append((String) p);
                    }
                }
                if (sb.length() > 0) {
                    return sb.toString();
                }
            }
        }
        return "";
    }

    /**
     * 让短信应用以为本机插着卡。
     *
     * 2026-12-29 23:2x 实测结论：在自带短信里点「发送信息」，弹的是
     * 「无法发送，请插入 SIM 卡。」——它在调用 SmsManager **之前**就先查了本机 SIM 状态，
     * 没卡直接拒。这就是为什么把 SmsManager 的 19 个 send* 入口全挂上也一个都不命中：
     * 请求压根没走到那一层。
     *
     * 所以短信这条路必须补"有卡"这个前提。只在本应用进程内伪造（作用域只有
     * com.android.mms / com.android.contacts），不动系统 TelephonyManager 服务端，
     * 别的应用看到的仍然是真实状态，不会把整台机器骗成双卡。
     */
    private void hookSim(XC_LoadPackage.LoadPackageParam lp) {
        // SIM_STATE_READY = 5（TelephonyManager.SIM_STATE_READY）
        final int READY = 5;
        String tmName = "android.telephony.TelephonyManager";
        Class<?> tm;
        try {
            tm = XposedHelpers.findClass(tmName, lp.classLoader);
        } catch (Throwable t) {
            XposedBridge.log("[nativedial] 找不到 TelephonyManager：" + t);
            return;
        }

        ret(tm, "getSimState", new Class<?>[]{}, READY);
        ret(tm, "getSimState", new Class<?>[]{int.class}, READY);
        ret(tm, "getSimOperatorName", new Class<?>[]{}, "中国移动");
        ret(tm, "getSimOperatorName", new Class<?>[]{int.class}, "中国移动");
        ret(tm, "getSimOperator", new Class<?>[]{}, "46000");
        ret(tm, "getSimOperator", new Class<?>[]{int.class}, "46000");
        ret(tm, "getNetworkOperatorName", new Class<?>[]{}, "中国移动");
        ret(tm, "getNetworkOperator", new Class<?>[]{}, "46000");
        ret(tm, "getSimCountryIso", new Class<?>[]{}, "cn");
        ret(tm, "getNetworkCountryIso", new Class<?>[]{}, "cn");
        // 有些 ROM 用 getSimSerialNumber / getSubscriberId 是否为空来判"有没有真卡"，
        // 给一串合法的假值比给 null 安全：null 会走到一些应用的 NPE 分支。
        ret(tm, "getSimSerialNumber", new Class<?>[]{}, "89860000000000000000");
        ret(tm, "getSubscriberId", new Class<?>[]{}, "460000000000000");
        ret(tm, "getLine1Number", new Class<?>[]{}, "10086");

        // 订阅层：ColorOS 短信在发之前还会问"默认短信卡是哪张"。
        String[] subCls = {"android.telephony.SubscriptionManager"};
        for (String cn : subCls) {
            Class<?> sm;
            try {
                sm = XposedHelpers.findClass(cn, lp.classLoader);
            } catch (Throwable t) {
                continue;
            }
            ret(sm, "getDefaultSmsSubscriptionId", new Class<?>[]{}, 1);
            ret(sm, "getDefaultDataSubscriptionId", new Class<?>[]{}, 1);
            ret(sm, "getDefaultVoiceSubscriptionId", new Class<?>[]{}, 1);
            // -1 = INVALID_SUBSCRIPTION_ID，很多判断写成 "== -1 就无卡"
            ret(sm, "getActiveSubscriptionInfoCount", new Class<?>[]{}, 1);
        }

        XposedBridge.log("[nativedial] SIM 状态伪造就绪（短信应用进程内）");
    }

    /** 把某个无副作用的方法固定返回一个值，并记一行"被查过"的日志。 */
    private void ret(Class<?> clazz, String name, Class<?>[] types, final Object value) {
        try {
            Object[] args = new Object[types.length + 1];
            System.arraycopy(types, 0, args, 0, types.length);
            args[types.length] = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(value);
                }
            };
            XposedHelpers.findAndHookMethod(clazz, name, args);
            XposedBridge.log("[nativedial] 伪造 " + clazz.getSimpleName() + "." + name
                    + " → " + value);
        } catch (Throwable t) {
            // 个别 ROM 上没有这个方法，正常
        }
    }

    /**
     * 接管 OPPO 短信自己的"有没有卡"判断。
     *
     * 栈追踪拿到的现场：点「发送信息」→ `CustomComposeMessageView.U2` → `com.oplus.mms.tool.f.A`
     * → `COUIAlertDialogBuilder.show` 弹出「无法发送，请插入 SIM 卡。」。
     * 也就是说 ColorOS 短信不查 AOSP 的 TelephonyManager/SubscriptionManager（那些已经伪造成
     * READY 了照样弹），而是走它自己的 `com.oplus.mms.tool.f` 工具类。
     *
     * 处理方式：这个类里的 boolean 判断统一返回 true 并记日志。只在 com.android.mms 进程内生效，
     * 影响面就是这一个应用；先让它能走到 SmsManager，再看发送是否被我们接住。
     */
    private void hookOplusMms(XC_LoadPackage.LoadPackageParam lp) {
        String[] names = {"com.oplus.mms.tool.f", "com.oplus.mms.tool.F"};
        for (String cn : names) {
            Class<?> c;
            try {
                c = XposedHelpers.findClass(cn, lp.classLoader);
            } catch (Throwable t) {
                continue;
            }
            // 先把整个类的签名打全：栈里只给了 `f.A:26`，不知道它返回什么、吃什么参数，
            // 就没法定"该拦它还是该改它的返回值"。这一步是纯读，不改变任何行为。
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                StringBuilder sig = new StringBuilder();
                for (Class<?> pt : m.getParameterTypes()) {
                    sig.append(sig.length() > 0 ? "," : "").append(pt.getSimpleName());
                }
                XposedBridge.log("[nativedial] 签名 " + cn + "." + m.getName()
                        + "(" + sig + ") -> " + m.getReturnType().getSimpleName());
            }

            int n = 0;
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.getReturnType() != boolean.class) {
                    continue;
                }
                final String mn = m.getName();
                try {
                    hookByTypes(c, m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log("[nativedial] 接管 " + "com.oplus.mms.tool.f." + mn
                                    + " → true（原判定被覆盖）");
                            param.setResult(true);
                        }
                    });
                    n++;
                } catch (Throwable ignore) {
                }
                XposedBridge.log("[nativedial] boolean 判定 " + mn + " 参数数=" + m.getParameterCount());
            }
            XposedBridge.log("[nativedial] " + cn + " 接管 " + n + " 个 boolean 判定");
        }
    }

    /**
     * 抓"弹框是谁弹的"。
     *
     * 伪造了 11 条 SIM/订阅相关 API 之后，点发送仍然弹「无法发送，请插入 SIM 卡。」，
     * 说明这个判断不走这些公开 API。与其继续猜，不如在 Dialog.show 上挂一枪，
     * 把调用栈打出来——栈里直接就是判定所在的类和方法，照着它去 hook 才不瞎。
     */
    private void hookDialog(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> dlg = XposedHelpers.findClass("android.app.Dialog", lp.classLoader);
            XposedHelpers.findAndHookMethod(dlg, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    StackTraceElement[] st = new Throwable().getStackTrace();
                    StringBuilder sb = new StringBuilder();
                    for (int i = 1; i < st.length && i < 34; i++) {
                        if (i > 1) {
                            sb.append(" <- ");
                        }
                        sb.append(st[i].getClassName()).append('.').append(st[i].getMethodName())
                                .append(':').append(st[i].getLineNumber());
                    }
                    XposedBridge.log("[nativedial] Dialog.show 栈: " + sb);
                }
            });
            XposedBridge.log("[nativedial] Dialog 栈追踪就绪");
        } catch (Throwable t) {
            XposedBridge.log("[nativedial] Dialog hook 失败：" + t);
        }
    }

    /**
     * 掐掉"无卡"提示框，看发送能否自己继续。
     *
     * 现场链条（栈追踪实测）：
     *   ComposeMessageView$q.onTouch → ConversationFragment.y1 → ComposeMessageView.p0
     *   → o0 → f0 → CustomComposeMessageView.M1 → U2 → com.oplus.mms.tool.f.A(Context)
     *   → COUIAlertDialogBuilder.show（「无法发送，请插入 SIM 卡。」）
     * `f.A(Context) -> AlertDialog` 是"造框并 show"的那一步，框是在它内部弹出的。
     * 所以先让它返回 null、什么都不弹：如果 f0 只是 `if(无卡){ M1(); return; }`，
     * 那这一步不足以让发送继续，需要再往下接管；如果它弹完还继续，就到此为止。
     */
    private void hookOplusNoSimDialog(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> f = XposedHelpers.findClass("com.oplus.mms.tool.f", lp.classLoader);
            XposedHelpers.findAndHookMethod(f, "A", android.content.Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            XposedBridge.log("[nativedial] 拦下无卡提示框 f.A(context)，返回 null");
                            param.setResult(null);
                        }
                    });
            XposedBridge.log("[nativedial] 无卡提示框已拦截");
        } catch (Throwable t) {
            XposedBridge.log("[nativedial] 拦截无卡框失败：" + t);
        }
    }

    /**
     * 观察"发送按钮回调"这一层手里都有什么。
     *
     * 拦住无卡弹框之后，界面留在编辑页、消息没发出去，说明 `f0` 判完无卡就直接 return 了，
     * 真正的发送根本没被调用。下一刀要落在有号码和正文的那一层，所以先把这几个混淆方法的
     * 实参摊开看一眼——纯读，不改行为。
     */
    private void hookMmsSendChain(XC_LoadPackage.LoadPackageParam lp) {
        String[][] spec = {
                {"com.android.mms.ui.conversation.ComposeMessageView", "p0", "o0", "f0"},
                {"com.oplus.mms.ui.conversation.CustomComposeMessageView", "M1", "U2"},
        };
        for (String[] one : spec) {
            Class<?> c;
            try {
                c = XposedHelpers.findClass(one[0], lp.classLoader);
            } catch (Throwable t) {
                continue;
            }
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                final String mn = m.getName();
                boolean hit = false;
                for (int i = 1; i < one.length; i++) {
                    if (one[i].equals(mn)) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) {
                    continue;
                }
                try {
                    hookByTypes(c, m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (off()) {
                                return;
                            }
                            // p0 是点「发送信息」的入口（实参是一个混淆类型的对象，不是 int）。
                            // 号码和正文不在参数里，在视图对象内部，所以从控件树取，
                            // 取全了就改投并吞掉原逻辑；取不全就放行，让它照常弹无卡提示。
                            if ("p0".equals(mn)) {
                                try {
                                    Object self = param.thisObject;
                                    if (self instanceof android.view.View) {
                                        // 用根视图而不是自身：收件人栏（RecipientsEditor）
                                        // 不在 ComposeMessageView 这棵子树里，实测只传自身
                                        // 会拿到"收件人=null、正文长度=4"。根视图覆盖整个窗口。
                                        String[] got = pickFromTree(
                                                ((android.view.View) self).getRootView());
                                        XposedBridge.log("[nativedial] 发送按钮 p0：收件人="
                                                + got[0] + " 正文长度="
                                                + (got[1] == null ? -1 : got[1].length()));
                                        if (got[0] != null && !got[0].isEmpty()
                                                && got[1] != null && !got[1].isEmpty()) {
                                            forward(got[0], got[1], param);
                                            return;
                                        }
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log(t);
                                }
                            }
                            XposedBridge.log("[nativedial] 发送链 " + mn
                                    + " 实参=" + describe(param.args));
                        }
                    });
                    XposedBridge.log("[nativedial] 已观察 " + one[0] + "." + mn
                            + " 参数数=" + m.getParameterCount());
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * 真正把"自带短信里点发送"接过来的地方。
     *
     * 前面已经把整条链摸清了：`ComposeMessageView.p0(int)` 是点「发送信息」的入口
     * （栈：ComposeMessageView$q.onTouch → ConversationFragment.y1 → p0），
     * 它内部 o0 → f0 判"有没有卡"，没卡就弹框并 return，请求永远到不了 SmsManager。
     * 而 p0 的实参只有一个 int，号码和正文都不在参数里，在视图对象内部。
     *
     * 所以这里不看参数，直接从这个 ComposeMessageView 的控件树里取：
     *   - 收件人框是 MultiAutoCompleteTextView（RecipientsEditor 就是它的子类）
     *   - 正文框是 EditText
     * 取到"号码 + 非空正文"就改投到安卓互联并吞掉原逻辑；取不到就放行，
     * 让它照常弹无卡提示，不至于点了没反应。
     */
    private void hookMmsSendButton(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> c = XposedHelpers.findClass(
                    "com.android.mms.ui.conversation.ComposeMessageView", lp.classLoader);
            XposedHelpers.findAndHookMethod(c, "p0", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (off()) {
                        return;
                    }
                    try {
                        Object self = param.thisObject;
                        if (!(self instanceof android.view.View)) {
                            return;
                        }
                        String[] got = pickFromTree((android.view.View) self);
                        String dest = got[0];
                        String body = got[1];
                        XposedBridge.log("[nativedial] 发送按钮 p0：收件人=" + dest
                                + " 正文长度=" + (body == null ? -1 : body.length()));
                        if (dest == null || dest.isEmpty() || body == null || body.isEmpty()) {
                            return; // 取不全就不动，免得把空短信发出去
                        }
                        forward(dest, body, param);
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }
            });
            XposedBridge.log("[nativedial] 发送按钮接管就绪");
        } catch (Throwable t) {
            XposedBridge.log("[nativedial] 发送按钮接管失败：" + t);
        }
    }

    /** 从一个视图树里取「收件人, 正文」。收件人取 MultiAutoCompleteTextView，正文取 EditText。 */
    private static String[] pickFromTree(android.view.View root) {
        final String[] dest = {null};
        final String[] body = {null};
        // 兜底候选：看起来像号码的可见文本。ColorOS 的收件人栏不一定是
        // MultiAutoCompleteTextView（可能是自绘的 Chip 栏），所以再按文本形态捞一遍。
        java.util.List<String> phoneLike = new java.util.ArrayList<>();
        java.util.ArrayDeque<android.view.View> q = new java.util.ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            android.view.View v = q.poll();
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    q.add(g.getChildAt(i));
                }
            }
            CharSequence txt = null;
            if (v instanceof android.widget.EditText) {
                txt = ((android.widget.EditText) v).getText();
            } else if (v instanceof android.widget.TextView) {
                txt = ((android.widget.TextView) v).getText();
            }
            String s = txt == null ? "" : txt.toString().trim();
            if (s.isEmpty()) {
                continue;
            }
            if (v instanceof android.widget.MultiAutoCompleteTextView) {
                // 收件人框：可能填了多个号码，用逗号/分号分隔，取第一个
                String first = s.split("[,;，；\\s]+")[0];
                if (dest[0] == null) {
                    dest[0] = first;
                }
            } else if (v instanceof android.widget.EditText) {
                if (body[0] == null) {
                    body[0] = s;
                }
            } else if (v.isShown()) {
                // 纯号码形态：3~20 位，只由数字/+/*/-/空格组成，且不是正文
                String t = s.replace(" ", "");
                if (t.matches("^[0-9+*\\-]{3,20}$")) {
                    phoneLike.add(t);
                }
            }
        }
        if (dest[0] == null && !phoneLike.isEmpty()) {
            dest[0] = phoneLike.get(0);
        }
        return new String[]{dest[0], body[0]};
    }

    private void hook(Class<?> clazz, String name, Class<?>... types) {
        try {
            // 最后一个参数是回调，前面是形参类型
            Object[] args = new Object[types.length + 1];
            System.arraycopy(types, 0, args, 0, types.length);
            args[types.length] = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (off()) {
                        return;
                    }
                    String dest = param.args[0] instanceof String ? (String) param.args[0] : null;
                    String text = param.args.length > 2 && param.args[2] instanceof String
                            ? (String) param.args[2] : "";
                    forward(dest, text, param);
                }
            };
            XposedHelpers.findAndHookMethod(clazz, name, args);
        } catch (Throwable t) {
            // 某个重载在特定 ROM 上不存在是正常的，别让它影响另一个
            Log.w(TAG, "hook " + name + "/" + types.length + " 不可用：" + t);
        }
    }

    private void forward(String dest, String body, XC_MethodHook.MethodHookParam param) {
        if (dest == null || dest.isEmpty()) {
            return;
        }
        Context ctx = app();
        if (ctx == null) {
            Log.w(TAG, "拿不到 Context，放行原生发送");
            return;
        }
        Intent i = new Intent(ACTION_SMS)
                .setClassName(TARGET_PKG, DIAL_RECEIVER)
                .putExtra("number", dest)
                .putExtra("body", body)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        ctx.sendBroadcast(i);
        param.setResult(null);
        Log.i(TAG, "短信已改投安卓互联 → " + dest + "（" + body.length() + " 字）");
        XposedBridge.log("[nativedial] 短信已改投 → " + dest + "（" + body.length() + " 字）");
    }

    // ---------------------------------------------------------------- 公共

    private static boolean off() {
        return new java.io.File(OFF_FILE).exists();
    }

    /** SmsManager 不是 Context 子类，只能从 ActivityThread 上取进程的 Application。 */
    private static Context app() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object o = at.getMethod("currentApplication").invoke(null);
            return o instanceof Context ? (Context) o : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
