package example;

import android.app.Activity;
import android.os.SystemClock;
import dev.amenhancer.plugin.api.AmppPlugin;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHooks;

public final class ChainPlugin extends AmppPlugin {
    @Override public void onLoad(PluginContext context) throws Exception {
        context.getHooks().intercept(Activity.class.getDeclaredMethod("onResume"),
                PluginHooks.PRIORITY_HIGH, false, chain -> {
                    long start = SystemClock.elapsedRealtime();
                    try {
                        return chain.proceed();
                    } finally {
                        context.log("Activity.onResume took " +
                                (SystemClock.elapsedRealtime() - start) + " ms", null);
                    }
                });
    }
}
