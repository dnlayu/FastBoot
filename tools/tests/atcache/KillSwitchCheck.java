package net.dnlayu.fastboot.neoforge;

/**
 * Groundwork validation finding K1: with the kill switch (-Dfastboot.enabled=false) the AT-cache status names the
 * kill switch, not at_target_cache=false. Run in its own JVM with -Dfastboot.enabled=false.
 */
public final class KillSwitchCheck {
    public static void main(String[] args) {
        if (Boolean.parseBoolean(System.getProperty("fastboot.enabled", "true"))) {
            throw new AssertionError("run with -Dfastboot.enabled=false");
        }
        AtTargetsCache.installOnce("kill-switch check");
        String status = AtTargetsCache.status();
        if (!"off (fastboot.enabled=false)".equals(status)) {
            throw new AssertionError("K1: kill switch status is '" + status + "'");
        }
        System.out.println("PASS: K1: kill switch status names fastboot.enabled=false");
    }
}
