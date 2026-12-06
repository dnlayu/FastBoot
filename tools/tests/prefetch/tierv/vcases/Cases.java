package vcases;
import java.util.*;
import java.util.stream.*;
import net.neoforged.neoforgespi.transformation.*;
import org.objectweb.asm.tree.ClassNode;

/** Synthetic class processors for the v3.1 selection verifier: the real shapes found in the survey, plus attacks. */
public final class Cases {
  static abstract class Base implements ClassProcessor {
    public ProcessorName name() { return new ProcessorName("vcases", getClass().getSimpleName().toLowerCase(Locale.ROOT)); }
    public ComputeFlags processClass(TransformationContext c) { return ComputeFlags.NO_REWRITE; }
  }

  /** V1, Connector's FabricASMClassGenerator shape: static final Set.of prefixes, loop + startsWith. Expect V. */
  public static final class V1PrefixSetOf extends Base {
    private static final Set<String> GEN = Set.of("com.chocohead.gen.mixin", "me.shedaniel.gen.mixin");
    public boolean handlesClass(SelectionContext c) {
      String name = c.type().getClassName();
      for (String p : GEN) if (name.startsWith(p)) return true;
      return false;
    }
  }
  /** V2, JustEnoughCharacters' JechCoreMod shape: private final HashSet from Collectors.toSet() in the constructor. Expect V. */
  public static final class V2CtorCollected extends Base {
    private final Set<String> targets;
    public V2CtorCollected() { targets = Stream.of("net/minecraft/client/gui/Font", "a/B").map(s -> s.replace('/', '.')).collect(Collectors.toSet()); }
    public boolean handlesClass(SelectionContext c) { if (c.empty()) return false; return targets.contains(c.type().getClassName()); }
  }
  /** V3, CustomSkinLoader shape: lazily computed plan behind a lock, through mod methods. Expect REFUSE. */
  public static final class V3LazyMemo extends Base {
    static final class Support {
      private final Object lock = new Object(); private volatile Set<String> plan;
      Set<String> targets() { Set<String> p = plan; if (p == null) synchronized (lock) { if (plan == null) plan = Set.of("x/Y"); p = plan; } return p; }
    }
    private static final Support SUPPORT = new Support();
    public boolean handlesClass(SelectionContext c) { return !c.empty() && SUPPORT.targets().contains(c.type().getInternalName()); }
  }
  /** V4, I18nUpdateMod shape: a static mod gate, reflection, try/catch. Expect REFUSE. */
  public static final class V4GateReflect extends Base {
    static boolean enabled() { return true; }
    public boolean handlesClass(SelectionContext c) {
      if (!enabled()) return false;
      try { Object t = c.getClass().getMethod("type").invoke(c); return "net/minecraft/client/Options".equals(((org.objectweb.asm.Type) t).getInternalName()); }
      catch (Exception e) { return false; }
    }
  }
  /** A1: the set is mutated later by another method. Expect REFUSE (not confined). */
  public static final class A1MutatedLater extends Base {
    private final Set<String> targets = new HashSet<>();
    public void addTarget(String s) { targets.add(s); }
    public boolean handlesClass(SelectionContext c) { return targets.contains(n2(c)); }
    static String n2(SelectionContext c) { return c.type().getClassName(); }
  }
  /** A1b: same, inline name. Expect REFUSE (addTarget mutates). */
  public static final class A1bMutatedLater extends Base {
    private final Set<String> targets = new HashSet<>();
    public void addTarget(String s) { targets.add(s); }
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }
  /** A2: the set escapes to another object during construction. Expect REFUSE. */
  public static final class A2Escapes extends Base {
    static final List<Set<String>> REG = new ArrayList<>();
    private final Set<String> targets;
    public A2Escapes() { Set<String> s = new HashSet<>(); s.add("a.B"); REG.add(s); targets = s; }
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }
  /** A3: a getter exposes the set. Expect REFUSE. */
  public static final class A3Getter extends Base {
    private final Set<String> targets = new HashSet<>();
    public Set<String> targets() { return targets; }
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }
  /** A4: a side-effect hook for an unselected class. Expect REFUSE. */
  public static final class A4Hook extends Base {
    static int fired;
    static void fire() { fired++; }
    public boolean handlesClass(SelectionContext c) { if (c.type().getClassName().equals("a.Hooked")) fire(); return false; }
  }
  /** A5: non-final field. Expect REFUSE. */
  public static final class A5NonFinal extends Base {
    private Set<String> targets = Set.of("a.B");
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }
  /** A6: a nest member (inner class) mutates the outer's private final set. Expect REFUSE. */
  public static final class A6Nestmate extends Base {
    private final Set<String> targets = new HashSet<>();
    final class Adder { void add(String s) { targets.add(s); } }
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }
  /** A7: a lambda in the selection method. Expect REFUSE. */
  public static final class A7Lambda extends Base {
    private static final Set<String> P = Set.of("a.");
    public boolean handlesClass(SelectionContext c) { String s = c.type().getClassName(); return P.stream().anyMatch(s::startsWith); }
  }
  /** A8: synchronized selection. Expect REFUSE. */
  public static final class A8Sync extends Base {
    private static final Set<String> P = Set.of("a.B");
    public synchronized boolean handlesClass(SelectionContext c) { return P.contains(c.type().getClassName()); }
  }
  /** A9: a static final field that aliases another class's mutable set. Expect REFUSE. */
  public static final class A9SharedStatic extends Base {
    static final class Registry { static final Set<String> SET = new HashSet<>(Set.of("a.B")); }
    private static final Set<String> S = Registry.SET;
    public boolean handlesClass(SelectionContext c) { return S.contains(c.type().getClassName()); }
  }
  /** A10: a custom collector whose supplier returns a shared set. Expect REFUSE. */
  public static final class A10CustomCollector extends Base {
    static final Set<String> SHARED = new HashSet<>();
    private final Set<String> targets = Stream.of("a.B").collect(Collectors.toCollection(() -> SHARED));
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }
  /** A11: string concatenation of a final package constant. Expect V. */
  public static final class A11Concat extends Base {
    private static final String PKG = "com.example.gen";
    public boolean handlesClass(SelectionContext c) { return c.type().getClassName().startsWith(PKG + "."); }
  }
  /** A12: constant false. Expect V, selects nothing. */
  public static final class A12False extends Base { public boolean handlesClass(SelectionContext c) { return false; } }
  /** A13: constant true. Expect V, selects everything. */
  public static final class A13True extends Base { public boolean handlesClass(SelectionContext c) { return true; } }
  /** A14: Guava ImmutableSet. Expect V. */
  public static final class A14Guava extends Base {
    private static final Set<String> S = com.google.common.collect.ImmutableSet.of("a.B", "c.D");
    public boolean handlesClass(SelectionContext c) { return S.contains(c.type().getClassName()); }
  }
  /** A15: an unmodifiable wrapper over a shared mutable set. Expect REFUSE. */
  public static final class A15Wrapper extends Base {
    static final Set<String> BACK = new HashSet<>(Set.of("a.B"));
    private static final Set<String> S = Collections.unmodifiableSet(BACK);
    public boolean handlesClass(SelectionContext c) { return S.contains(c.type().getClassName()); }
  }
  /** A16: an array field. Expect REFUSE. */
  public static final class A16Array extends Base {
    private static final String[] P = { "a." };
    public boolean handlesClass(SelectionContext c) { return c.type().getClassName().startsWith(P[0]); }
  }
  /** A17: throws for some names. Expect REFUSE. */
  public static final class A17Throws extends Base {
    public boolean handlesClass(SelectionContext c) { if (c.type().getClassName().isEmpty()) throw new IllegalStateException(); return false; }
  }
  /** A18: inherits a verified selection from a mod superclass. Expect V (the superclass method is analysed). */
  public static class A18Parent extends Base {
    private static final Set<String> S = Set.of("a.B");
    public boolean handlesClass(SelectionContext c) { return S.contains(c.type().getClassName()); }
  }
  public static final class A18Child extends A18Parent { }
  /** A19: verified, then a mod adds to the set by reflection (residual 3); the size R-row must catch it. */
  public static final class A19Reflective extends Base {
    private final Set<String> targets = new HashSet<>(Set.of("a.B"));
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }
  /** A20: a TreeSet with a custom comparator (contains runs mod code). Expect REFUSE. */
  public static final class A20Comparator extends Base {
    private final Set<String> targets = new TreeSet<>(Comparator.comparing(String::length));
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }
  /** A21: a map of non-String values (a mod object's equals/hashCode could run). Expect REFUSE. */
  public static final class A21MapObjects extends Base {
    record Key(String s) {}
    private static final Map<String, Key> M = Map.of("a.B", new Key("x"));
    public boolean handlesClass(SelectionContext c) { return M.containsKey(c.type().getClassName()); }
  }
  /** S1, LibX shape: a SimpleClassProcessor. Expect S. */
  public static final class S1Simple extends SimpleClassProcessor {
    public ProcessorName name() { return new ProcessorName("vcases", "s1"); }
    public void transform(ClassNode n, SimpleTransformationContext c) {}
    public Set<Target> targets() { return Set.of(new Target("net.minecraft.world.level.block.Block")); }
  }
  /** S2, SkyblockBuilder shape: a SimpleMethodProcessor. Expect S. */
  public static final class S2SimpleMethod extends SimpleMethodProcessor {
    public ProcessorName name() { return new ProcessorName("vcases", "s2"); }
    public void transform(org.objectweb.asm.tree.MethodNode n, SimpleTransformationContext c) {}
    public Set<Target> targets() { return Set.of(new Target("net.minecraft.server.MinecraftServer", "tick", "()V")); }
  }
}
