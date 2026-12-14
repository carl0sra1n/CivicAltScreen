package de.robv.android.xposed;

import java.lang.reflect.Member;

// Declaration for javac only.
public final class XposedBridge {
    public static native void log(String text);
    public static native void log(Throwable error);
    public static native XC_MethodHook.Unhook hookMethod(Member target, XC_MethodHook hook);
}
