package de.robv.android.xposed;

// Declarations for javac. Xposed supplies these classes at runtime.
public abstract class XC_MethodHook {
    protected void beforeHookedMethod(MethodHookParam parameter) throws Throwable {}
    protected void afterHookedMethod(MethodHookParam parameter) throws Throwable {}

    public static final class MethodHookParam {
        public Object thisObject;
        public Object[] args;
        public native boolean hasThrowable();
        public native Object getResult();
        public native void setResult(Object result);
    }

    public final class Unhook {}
}
