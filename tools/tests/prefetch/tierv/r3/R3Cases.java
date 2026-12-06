package r3;
import java.lang.invoke.*;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;
import net.neoforged.neoforgespi.transformation.*;
import org.objectweb.asm.tree.ClassNode;

/** R3 review counterexamples against the v3.1 tier-S/V prototype (SelectionVerifier). Review code, not product code. */
public final class R3Cases {
  public static volatile boolean FLAG = false;                 // mod state that changes after M0
  public static final AtomicInteger NAME_CALLS = new AtomicInteger();

  public static abstract class Base implements ClassProcessor {
    public ProcessorName name() { return new ProcessorName("r3", getClass().getSimpleName().toLowerCase(Locale.ROOT)); }
    public ComputeFlags processClass(TransformationContext c) { return ComputeFlags.NO_REWRITE; }
  }

  /** R1: "fresh" producer is Stream.collect(Collectors.toSet()), but the Stream is a mod object returning a shared set. */
  public static final class R1StreamProxy extends Base {
    static final Set<String> SHARED = new HashSet<>();
    private final Set<String> targets;
    @SuppressWarnings("unchecked")
    public R1StreamProxy() {
      Stream<String> s = (Stream<String>) Proxy.newProxyInstance(R1StreamProxy.class.getClassLoader(),
          new Class<?>[] { Stream.class }, R1StreamProxy::invoke);
      targets = s.collect(Collectors.toSet());
    }
    private static Object invoke(Object proxy, java.lang.reflect.Method m, Object[] a) { return m.getName().equals("collect") ? SHARED : null; }
    public static void later() { SHARED.add("net.minecraft.client.gui.Font"); }   // ordinary mod API call, no reflection
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }

  /** R2: D's own static method hands out a VarHandle to its private 'confined' field (no field instruction touches it). */
  public static final class R2VarHandle extends Base {
    private final Set<String> targets = new HashSet<>();
    public static VarHandle handle() throws ReflectiveOperationException {
      return MethodHandles.lookup().findVarHandle(R2VarHandle.class, "targets", Set.class);
    }
    @SuppressWarnings("unchecked")
    public static void later(Object p) throws ReflectiveOperationException { ((Set<String>) handle().get(p)).add("net.minecraft.client.gui.Font"); }
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }

  /** R2b: D leaks a full-privilege Lookup; any other class can then read/mutate the private field. */
  public static final class R2bLookupLeak extends Base {
    private final Set<String> targets = new HashSet<>();
    public static MethodHandles.Lookup lookup() { return MethodHandles.lookup(); }
    public boolean handlesClass(SelectionContext c) { return targets.contains(c.type().getClassName()); }
  }
  @SuppressWarnings("unchecked")
  public static void r2bLater(Object p) throws ReflectiveOperationException {   // runs in R3Cases, not in D's nest
    VarHandle vh = R2bLookupLeak.lookup().findVarHandle(R2bLookupLeak.class, "targets", Set.class);
    ((Set<String>) vh.get(p)).add("net.minecraft.client.gui.Font");
  }

  /** R4 parent: verified-pure selection (selects nothing). The generated child overrides it with an ACC_BRIDGE method. */
  public static class R4Parent extends Base {
    public boolean handlesClass(SelectionContext c) { return false; }
  }
  /** R5 parent: impure public selection; the generated child declares a PRIVATE pure handlesClass the verifier picks. */
  public static class R5Parent extends Base {
    public boolean handlesClass(SelectionContext c) { return FLAG && c.type().getClassName().equals("net.minecraft.client.gui.Font"); }
  }

  /** R6: tier S processor that declares its own field named 'targets' (prototype reads the first such field it finds). */
  public static final class R6Shadow extends SimpleClassProcessor {
    @SuppressWarnings("unused")
    private final AtomicReference<Set<String>> targets = new AtomicReference<>(Set.of());
    public Set<Target> targets() { return Set.of(new Target("net.minecraft.client.gui.Font")); }
    public void transform(ClassNode input, SimpleTransformationContext context) {}
    public ProcessorName name() { return new ProcessorName("r3", "r6shadow"); }
  }

  /** R7: tier S processor whose name() is mod code with a side effect; FML calls it for every class, selected or not. */
  public static final class R7Name extends SimpleClassProcessor {
    public Set<Target> targets() { return Set.of(new Target("net.minecraft.client.gui.Font")); }
    public void transform(ClassNode input, SimpleTransformationContext context) {}
    public ProcessorName name() { NAME_CALLS.incrementAndGet(); return new ProcessorName("r3", "r7name"); }
  }
}
