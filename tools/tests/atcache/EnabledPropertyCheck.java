package net.dnlayu.fastboot;

/**
 * 2.0 groundwork review: -Dfastboot.enabled accepts only true/false (any case, trimmed); anything else keeps FastBoot
 * enabled with one warning. Run in its own JVM with -Dfastboot.enabled=tru (a typo): ENABLED must be true.
 */
public final class EnabledPropertyCheck {
    static int passed;

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("enabled property FAILED: " + what);
        }
        passed++;
        System.out.println("PASS: " + what);
    }

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("once")) {
            // only the JVM-wide value: its one warning line is all this prints
            if (!FastBootConfig.ENABLED) {
                throw new AssertionError("a bad -Dfastboot.enabled disabled FastBoot");
            }
            return;
        }
        check(FastBootConfig.ENABLED && "tru".equals(System.getProperty("fastboot.enabled")),
                "a typo (-Dfastboot.enabled=tru) keeps FastBoot enabled");
        check(FastBootConfig.enabledProperty(null), "absent: enabled");
        check(FastBootConfig.enabledProperty("true") && FastBootConfig.enabledProperty("TRUE")
                && FastBootConfig.enabledProperty(" True "), "true in any case, trimmed: enabled");
        check(!FastBootConfig.enabledProperty("false") && !FastBootConfig.enabledProperty("FALSE")
                && !FastBootConfig.enabledProperty(" False\\t".replace("\\t", "\t")), "false in any case, trimmed: the kill switch");
        for (String bad : new String[] {"1", "0", "yes", "no", "off", "tru", "fasle", ""}) {
            check(FastBootConfig.enabledProperty(bad), "'" + bad + "' is not true/false: stays enabled (one warning)");
        }
        System.out.println("enabled property: " + passed + " checks passed");
    }
}
