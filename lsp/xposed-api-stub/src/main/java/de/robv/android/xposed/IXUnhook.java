package de.robv.android.xposed;

/**
 * Xposed API 桩：解绑句柄。
 * 只用于让 `findAndHookMethod` 的返回类型与框架一致——返回类型也进字节码描述符，
 * 写成 void 会在运行时抛 NoSuchMethodError。
 */
public interface IXUnhook<T> {

    T getCallback();

    void unhook();
}
