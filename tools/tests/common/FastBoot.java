// Test stub: the real FastBoot.java needs Minecraft's LogUtils. Same LOGGER type (slf4j).
package net.dnlayu.fastboot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FastBoot {
    public static final String MOD_ID = "fastboot";
    public static final Logger LOGGER = LoggerFactory.getLogger("FastBoot");

    private FastBoot() {
    }
}
