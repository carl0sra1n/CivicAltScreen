package de.robv.android.xposed;

// Declaration for javac only.
public interface IXposedHookZygoteInit {
    void initZygote(StartupParam parameter) throws Throwable;

    final class StartupParam {}
}
