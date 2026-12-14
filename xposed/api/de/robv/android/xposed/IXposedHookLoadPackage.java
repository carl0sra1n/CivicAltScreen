package de.robv.android.xposed;

import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

// Declaration for javac only. The installed Xposed bridge supplies the runtime API.
public interface IXposedHookLoadPackage {
    void handleLoadPackage(LoadPackageParam parameter) throws Throwable;
}
