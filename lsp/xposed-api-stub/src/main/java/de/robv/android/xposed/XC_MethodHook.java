package de.robv.android.xposed;

import java.lang.reflect.Member;

/**
 * Xposed 方法 hook 回调桩。afterHookedMethod / beforeHookedMethod 由子类覆写。
 *
 * 内部类 Unhook 不是装饰：`XposedHelpers.findAndHookMethod` 的返回类型就是这个类，
 * 返回类型同样构成字节码描述符的一部分。桩里漏掉它，模块在真机上加载时就会
 * 抛 NoSuchMethodError（2026-12-29 实测踩过）。
 */
public abstract class XC_MethodHook implements Comparable<XC_MethodHook> {

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
        // 默认什么都不做
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
        // 默认什么都不做
    }

    @Override
    public int compareTo(XC_MethodHook other) {
        return 0;
    }

    public static final class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;

        private Object result;
        private Throwable throwable;

        public Object getResult() {
            return result;
        }

        public void setResult(Object result) {
            this.result = result;
            this.throwable = null;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        public void setThrowable(Throwable throwable) {
            this.throwable = throwable;
        }

        public boolean hasThrowable() {
            return throwable != null;
        }

        public Object getResultOrThrowable() throws Throwable {
            if (throwable != null) throw throwable;
            return result;
        }
    }

    /** 与框架同名的解绑句柄，只保留签名的壳。 */
    public class Unhook implements IXUnhook<XC_MethodHook> {
        private final Member hookMethod;

        public Unhook(Member hookMethod) {
            this.hookMethod = hookMethod;
        }

        public Member getHookedMethod() {
            return hookMethod;
        }

        @Override
        public XC_MethodHook getCallback() {
            return XC_MethodHook.this;
        }

        @Override
        public void unhook() {
            // 桩实现：真机上由框架的同名类接管
        }
    }
}
