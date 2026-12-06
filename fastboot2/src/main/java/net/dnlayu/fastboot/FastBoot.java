// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

/** Loader-neutral constants. The loader entry points only log through here. */
public final class FastBoot {
    public static final String MOD_ID = "fastboot";
    public static final Logger LOGGER = LogUtils.getLogger();

    private FastBoot() {
    }

    /** Logged once by the loader entry point when the mod is constructed. */
    public static void logStartup() {
        if (FastBootConfig.ENABLED) {
            FastBootConfig.Values config = FastBootConfig.get();
            LOGGER.info("FastBoot {} loaded (enabled; skip_startup_fade={}, at_target_cache={}, prefetch={}); {} hooks"
                            + " expected: {}",
                    BuildInfo.VERSION, config.skipStartupFade(), config.atTargetCache(), config.prefetch(),
                    HookSelfCheck.HOOKS.size(), HookSelfCheck.labels());
        } else {
            LOGGER.info("FastBoot {} disabled (fastboot.enabled=false): 0 hooks applied.", BuildInfo.VERSION);
        }
    }
}
