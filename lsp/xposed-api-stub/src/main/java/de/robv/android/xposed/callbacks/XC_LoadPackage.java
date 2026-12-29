package de.robv.android.xposed.callbacks;

/**
 * 运行时由 LSPosed 提供，这里只保留 hook 代码会用到的字段。
 */
public class XC_LoadPackage {

    public static class LoadPackageParam {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
        public boolean isFirstApplication;
    }
}
