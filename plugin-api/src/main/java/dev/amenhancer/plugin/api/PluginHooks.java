package dev.amenhancer.plugin.api;

import java.lang.reflect.Executable;

public interface PluginHooks {
    int PRIORITY_HIGHEST = Integer.MAX_VALUE;
    int PRIORITY_HIGH = 100;
    int PRIORITY_DEFAULT = 50;
    int PRIORITY_LOW = 0;
    int PRIORITY_LOWEST = Integer.MIN_VALUE;

    /** Deoptimize a specific executable, typically a caller that inlined the hooked method. */
    boolean deoptimize(Executable target);

    PluginRegistration observe(Executable target, PluginObserver callback);
    PluginRegistration observe(Executable target, int priority, PluginObserver callback);
    PluginRegistration hook(Executable target, boolean exclusive, PluginHook callback);
    PluginRegistration hook(Executable target, int priority, boolean exclusive, PluginHook callback);
    PluginRegistration intercept(Executable target, boolean exclusive, PluginInterceptor interceptor);
    PluginRegistration intercept(Executable target, int priority, boolean exclusive, PluginInterceptor interceptor);
}
