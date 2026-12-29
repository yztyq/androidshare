package de.robv.android.xposed;

/**
 * 运行时由 LSPosed 接管；桩实现只做日志。
 *
 * 这个模块是纯 java-library（不引 android.jar），所以走反射调 android.util.Log，
 * 避免把 platform jar 绑进构建脚本；拿不到 Log 时退化成 stdout。
 */
public final class XposedBridge {

    public static final String TAG = "AndroidShareVircomm";

    public static void log(String text) {
        println(3 /* INFO */, text);
    }

    public static void log(Throwable t) {
        if (t == null) {
            return;
        }
        StringBuilder sb = new StringBuilder("hook error: ").append(t);
        for (StackTraceElement e : t.getStackTrace()) {
            sb.append("\n\tat ").append(e);
        }
        println(6 /* ERROR */, sb.toString());
    }

    private static void println(int priority, String message) {
        try {
            Class<?> log = Class.forName("android.util.Log");
            java.lang.reflect.Method m =
                    log.getMethod("println", int.class, String.class, String.class);
            m.invoke(null, priority, TAG, message);
            return;
        } catch (Throwable ignored) {
            // 落到 stdout
        }
        System.out.println(TAG + ": " + message);
    }

    private XposedBridge() {
    }
}
