// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * The frozen copy of Mixin's selection state and FastBoot's replica of {@code MixinProcessor.couldTransformClass}
 * (design §3.5, v2 §5.2): coprocessors (NestHost {@code nestHosts}, Accessor {@code accessorMixins} when the
 * compatibility level supports METHODS_IN_INTERFACES, 0.16.x SyntheticInner {@code syntheticInnerClasses}), then a
 * config's package match, then a config's {@code mixinMapping}. Names are normalised to dots, so a slash-form key can
 * only make the replica answer "could transform" more often (P then leaves the class to the game). Read-only on P.
 */
public final class MixinReplica {
    final Set<String> targets;
    final String[] packages;
    final Set<String> nestHosts;
    final Set<String> accessors;
    final Set<String> syntheticInner;
    /**
     * NH rule (v2 §5.3): the outer-class prefixes of every target (here), plus the targets' NestHost attributes (added
     * by P before its loop, from the bytes).
     */
    volatile Set<String> potentialNestHosts;

    public MixinReplica(Set<String> targets, String[] packages, Set<String> nestHosts, Set<String> accessors,
            Set<String> syntheticInner) {
        this.targets = Collections.unmodifiableSet(targets);
        this.packages = packages.clone();
        this.nestHosts = Collections.unmodifiableSet(nestHosts);
        this.accessors = Collections.unmodifiableSet(accessors);
        this.syntheticInner = Collections.unmodifiableSet(syntheticInner);
        this.potentialNestHosts = Collections.unmodifiableSet(outerPrefixes(targets));
    }

    public boolean couldTransform(String name) {
        if (nestHosts.contains(name) || syntheticInner.contains(name) || accessors.contains(name)) {
            return true;
        }
        for (String p : packages) {
            if (name.startsWith(p)) {
                return true;
            }
        }
        return targets.contains(name);
    }

    public boolean isPotentialNestHost(String name) {
        return potentialNestHosts.contains(name);
    }

    public int targetCount() {
        return targets.size();
    }

    public String[] targetArray() {
        return targets.toArray(new String[0]);
    }

    /** Ad4: Mixin's and MixinExtras' generated names (v2 §8 item 4). */
    public static boolean isSynthetic(String n) {
        if (n.startsWith("org.spongepowered.asm.synthetic.") || n.contains("$Anonymous$")) {
            return true;
        }
        if (n.startsWith("com.llamalad7.mixinextras.") && n.contains(".generated.")) {
            return true;
        }
        int d = n.lastIndexOf('$');
        if (d >= 0 && n.length() - d - 1 == 32) {
            for (int i = d + 1; i < n.length(); i++) {
                char c = n.charAt(i);
                if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /** NH rule part 1: every outer-class prefix of every target (the NestHost attributes are added by P). */
    static Set<String> outerPrefixes(Set<String> targets) {
        Set<String> s = new HashSet<String>();
        for (String t : targets) {
            String p = t;
            int d;
            while ((d = p.lastIndexOf('$')) > 0) {
                p = p.substring(0, d);
                s.add(p);
            }
        }
        return s;
    }
}
