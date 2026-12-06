// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

/**
 * Why prefetch is off for this launch (design §3.2, §S.6). Decided once on M0, before P exists. The player sees
 * exactly one plain INFO line ({@link #line()}); the technical detail goes to DEBUG ({@link #detail}). Never a WARN,
 * never a stack trace (compatibility first). Logging itself happens in {@code Prefetch}, never here: this class is
 * part of P's static closure (R4 finding 4) and must not reach FastBoot's logger.
 */
public final class Refusal {
    /** Reason codes. {@code {}} in a template is replaced by the subject (a jar, a flag, a version). */
    public enum Kind {
        CONFIG_OFF("is off ({} in fastboot.properties)."),
        FEW_CPUS("is off on this computer (it needs at least 4 processor threads)."),
        UNCLEAN("is off for this mod set because the last two starts did not finish loading. It turns back on by"
                + " itself when the mods change, or delete {} to try again."),
        LOADER("is not available for this mod loader ({}) yet."),
        UNKNOWN_BUILD("is off because this {} build is newer than the ones FastBoot has checked. A FastBoot update"
                + " will cover it."),
        JAVA_VERSION("is off with Java {} on this game version (Java 21 to 25 are supported)."),
        JAVA_RUNTIME("is off on this Java runtime ({}); it runs on the standard OpenJDK (HotSpot) runtime."),
        JAVA_OPTION("is off with this Java option ({})."),
        AGENT("is off because a Java agent is active."),
        DIAGNOSTIC("is off because a Java diagnostic setting is on ({})."),
        LAYOUT("is off in this setup ({}); it runs in a normal game installation."),
        CLASS_PATH("is off because a mod jar ({}) asks Java to load extra jars, which FastBoot can't follow safely."),
        MIXIN("is off because Mixin was not in the state FastBoot checks for at startup ({})."),
        COMPONENT("is off because this setup uses a component FastBoot hasn't checked ({})."),
        PRIVILEGE("is off because this Java setup doesn't give it the access it needs ({})."),
        CLASS_TRANSFORMER("is off because a mod ({}) changes game classes in a way FastBoot can't check."),
        RECORDER("could not record this mod set's startup classes ({}); it stays off until the next launch."),
        INTERNAL("is off for this launch because its startup check hit an unexpected problem ({}).");

        final String template;

        Kind(String template) {
            this.template = template;
        }
    }

    public final Kind kind;
    public final String subject;
    public final String detail;

    public Refusal(Kind kind, String subject, String detail) {
        this.kind = kind;
        this.subject = subject == null ? "" : subject;
        this.detail = detail == null ? "" : detail;
    }

    public static Refusal of(Kind kind, String subject) {
        return new Refusal(kind, subject, subject);
    }

    public static Refusal of(Kind kind, String subject, String detail) {
        return new Refusal(kind, subject, detail);
    }

    /** The one INFO line. */
    public String line() {
        String body = kind.template;
        int at = body.indexOf("{}");
        if (at >= 0) {
            body = body.substring(0, at) + subject + body.substring(at + 2);
        }
        return "FastBoot: background class loading " + body + " Everything else in FastBoot works.";
    }

    /** Short form for the self-check clause: {@code prefetch: off (<short>)}. */
    public String shortText() {
        String name = kind.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
        return subject.isEmpty() ? name : name + ": " + subject;
    }
}
