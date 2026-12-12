package dev.amenhancer.plugin.api;

@FunctionalInterface
public interface PluginInterceptor {
    /** Return the replacement result or rethrow the original downstream failure unchanged. */
    Object intercept(PluginChain chain) throws Throwable;
}
