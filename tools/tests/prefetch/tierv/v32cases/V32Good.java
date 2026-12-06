package v32cases;

import java.util.*;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ProcessorName;

/** Design v3.2: positive shapes for the strict verifier, in their own nest (V32Cases' nest holds R14's reflective writer). */
public final class V32Good {
    public abstract static class Base implements ClassProcessor {
        static final ProcessorName ID = new ProcessorName("v32", "good");
        public ProcessorName name() { return ID; }
        public ComputeFlags processClass(TransformationContext c) { return ComputeFlags.NO_REWRITE; }
    }
    /** V5: Map.of lookup with String values. Expect V. */
    public static final class V5MapGet extends Base {
        static final Map<String, String> M = Map.of("a.B", "x", "c.D", "y");
        public boolean handlesClass(SelectionContext c) { return M.get(c.type().getClassName()) != null; }
    }
    /** V6: Collections.emptySet(). Expect V (selects nothing). */
    public static final class V6Empty extends Base {
        final Set<String> s = Collections.emptySet();
        public boolean handlesClass(SelectionContext c) { return s.contains(c.type().getClassName()); }
    }
    /** V7: a switch on the class name (hashCode + lookupswitch + equals). Expect V. */
    public static final class V7Switch extends Base {
        public boolean handlesClass(SelectionContext c) {
            switch (c.type().getClassName()) {
                case "a.B", "c.D": return true;
                default: return false;
            }
        }
    }
    /** N2: name() as LibX/SkyblockBuilder/JustEnoughCharacters write it. Expect name OK. */
    public static final class N2NameNew extends Base {
        public ProcessorName name() { return new ProcessorName("v32", "n2"); }
        public boolean handlesClass(SelectionContext c) { return false; }
    }
    /** N4: name() built from getClass() (pure, but not one of the two constant shapes). Expect name REFUSE. */
    public static final class N4NameGetClass extends Base {
        public ProcessorName name() { return new ProcessorName("v32", getClass().getSimpleName().toLowerCase(Locale.ROOT)); }
        public boolean handlesClass(SelectionContext c) { return false; }
    }
    /** N5: name() from a non-final static. Expect name REFUSE. */
    public static final class N5NameNonFinal extends Base {
        static ProcessorName N = new ProcessorName("v32", "n5");
        public ProcessorName name() { return N; }
        public boolean handlesClass(SelectionContext c) { return false; }
    }
}
