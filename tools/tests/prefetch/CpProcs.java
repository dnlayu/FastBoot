// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import net.neoforged.neoforgespi.transformation.SimpleClassProcessor;
import net.neoforged.neoforgespi.transformation.SimpleTransformationContext;
import org.objectweb.asm.tree.ClassNode;

import java.util.Set;

/** CpSmoke's mod processors: one tier S (FML's simple family), one tier V (Connector's generator shape). */
final class Procs {
    private Procs() {
    }

    /** Tier S: a SimpleClassProcessor; name() is a static final constant (rule N, getstatic shape). */
    public static final class ModS extends SimpleClassProcessor {
        static final ProcessorName NAME = new ProcessorName("cpsmoke", "mods");

        @Override
        public ProcessorName name() {
            return NAME;
        }

        @Override
        public Set<Target> targets() {
            return Set.of(new Target("fix.STarget"));
        }

        @Override
        public void transform(ClassNode input, SimpleTransformationContext context) {
        }
    }

    /** Tier V: prefixes from Set.of, a for-each over them; name() is new ProcessorName(ldc, ldc). */
    public static final class ModV implements ClassProcessor {
        private static final Set<String> PREFIXES = Set.of("fix.v.");

        @Override
        public ProcessorName name() {
            return new ProcessorName("cpsmoke", "modv");
        }

        @Override
        public boolean handlesClass(SelectionContext c) {
            String n = c.type().getClassName();
            for (String p : PREFIXES) {
                if (n.startsWith(p)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public ComputeFlags processClass(TransformationContext c) {
            return ComputeFlags.NO_REWRITE;
        }
    }
}
