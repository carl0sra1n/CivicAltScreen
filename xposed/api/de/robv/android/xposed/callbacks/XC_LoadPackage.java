package de.robv.android.xposed.callbacks;

// Declaration for javac only.
public abstract class XC_LoadPackage {
    public static final class LoadPackageParam {
        public String packageName;
        public ClassLoader classLoader;
    }
}
