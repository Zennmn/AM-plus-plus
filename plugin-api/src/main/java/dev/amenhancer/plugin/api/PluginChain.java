package dev.amenhancer.plugin.api;

import java.lang.reflect.Executable;

/** Valid only on the intercepting thread until intercept returns. Proceed at most once. */
public interface PluginChain {
    Executable getExecutable();
    Object getThisObject();
    Object getArg(int index);
    /** Shallow copy. Pass it to proceed(args) to apply changes. */
    Object[] getArgs();
    Object proceed() throws Throwable;
    Object proceed(Object[] args) throws Throwable;
}
