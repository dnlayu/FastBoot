package v32cases;

import java.util.*;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ProcessorName;

/** Design v3.2: new attacks on the strict tier-V verifier (R9-R14) and positive shapes (V5-V7, N1/N2). */
public final class V32Cases {
    public abstract static class Base implements ClassProcessor {
        static final ProcessorName ID = new ProcessorName("v32", "base");
        public ProcessorName name() { return ID; }                                 // Connector's constant shape
        public ComputeFlags processClass(TransformationContext c) { return ComputeFlags.NO_REWRITE; }
    }
    /** R9: the processor is a CharSequence; String.contains(this) calls this.toString() (mod code). */
    public static final class R9CharSeqThis extends Base implements CharSequence {
        int calls;
        public boolean handlesClass(SelectionContext c) { return c.type().getClassName().contains(this); }
        public int length() { return 0; }
        public char charAt(int i) { return 'x'; }
        public CharSequence subSequence(int a, int b) { return ""; }
        @Override public String toString() { calls++; return "zzz"; }
    }
    /** R9b: Set.of(...).contains(this) hashes the ARGUMENT: this.hashCode() is mod code. */
    public static final class R9bSetContainsThis extends Base {
        static final Set<Object> S = Set.of("a.B");
        int calls;
        public boolean handlesClass(SelectionContext c) { return S.contains(this) || c.type().getClassName().isEmpty(); }
        @Override public int hashCode() { calls++; return 1; }
    }
    /** R10: a loop that never ends for some names (would hang M0). */
    public static final class R10Spin extends Base {
        public boolean handlesClass(SelectionContext c) {
            String n = c.type().getClassName();
            int i = 0;
            while (n.charAt(i) != '#') { i++; if (i >= n.length()) i = 0; }
            return false;
        }
    }
    /** R10b: an iterator loop that never advances. */
    public static final class R10bIterNoNext extends Base {
        static final List<String> L = List.of("a.");
        public boolean handlesClass(SelectionContext c) {
            Iterator<String> it = L.iterator();
            while (it.hasNext()) { if (c.type().getClassName().isEmpty()) return true; }
            return false;
        }
    }
    /** R11: a class literal (resolves/loads a class on M0 and later on the game thread). */
    public static final class R11LdcClass extends Base {
        public boolean handlesClass(SelectionContext c) { return c.type().getClassName().equals(String.valueOf(V32Cases.class.getName())); }
    }
    /** R12: string concatenation with an object operand (runs its toString()). */
    public static final class R12ConcatThis extends Base {
        public boolean handlesClass(SelectionContext c) { return ("p." + this).startsWith(c.type().getClassName()); }
    }
    /** R14: an immutable static final set, but a nestmate rewrites the field by reflection after M0. */
    public static final class R14NestReflect extends Base {
        static final Set<String> S = Set.of("a.B");
        public boolean handlesClass(SelectionContext c) { return S.contains(c.type().getClassName()); }
        static final class Later {
            static void run() throws Exception {
                var f = R14NestReflect.class.getDeclaredField("S");
                f.setAccessible(true);
            }
        }
    }
}
