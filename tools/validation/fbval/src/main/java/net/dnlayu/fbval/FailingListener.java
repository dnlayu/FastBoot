package net.dnlayu.fbval;

import net.minecraft.server.packs.resources.ReloadableResourceManager;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;

/**
 * Makes the client reloads named in {@code fbval.fail_reloads} fail for real: it is one more reload
 * listener whose apply step throws, so the reload instance's future completes exceptionally and
 * vanilla's error path runs (checkExceptions throws, error callback, rollback/recovery). A broken
 * resource would only be logged and replaced, which does not exercise that path (review, item 4).
 */
final class FailingListener implements ResourceManagerReloadListener {
    static void register(Object manager) {
        ((ReloadableResourceManager) manager).registerReloadListener(new FailingListener());
        Val.event("FAIL_LISTENER registered; failing client reloads " + Val.FAIL_RELOADS);
    }

    @Override
    public void onResourceManagerReload(ResourceManager resourceManager) {
        int n = Val.createReloads;
        if (Val.FAIL_RELOADS.contains(n)) {
            Val.event("INJECTED_FAILURE reload=" + n);
            throw new IllegalStateException("fbval: injected failure in client reload #" + n);
        }
    }
}
