package vcases;
import java.util.*;
import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

/** Synthetic boot-layer launch plugins (ModLauncher, NeoForge 1.21.1-1.21.8). */
public final class MlCases {
  static abstract class Base implements ILaunchPluginService {
    public String name() { return getClass().getSimpleName(); }
    public boolean processClass(Phase p, ClassNode n, Type t) { return false; }
  }
  /** M1: prefix, two-arg form. Expect V. */
  public static final class M1Prefix extends Base {
    private static final String P = "com.example.gen.";
    public EnumSet<Phase> handlesClass(Type t, boolean empty) {
      return t.getClassName().startsWith(P) ? EnumSet.of(Phase.AFTER) : EnumSet.noneOf(Phase.class);
    }
  }
  /** M2: every class. Expect V, selects everything. */
  public static final class M2All extends Base {
    public EnumSet<Phase> handlesClass(Type t, boolean empty) { return EnumSet.of(Phase.BEFORE); }
  }
  /** M3: counts calls. Expect REFUSE. */
  public static final class M3Stateful extends Base {
    private int calls;
    public EnumSet<Phase> handlesClass(Type t, boolean empty) { calls++; return EnumSet.noneOf(Phase.class); }
  }
  /** M4: three-arg form, reason-sensitive. Expect V. */
  public static final class M4Reason extends Base {
    private static final Set<String> S = Set.of("a.B");
    public EnumSet<Phase> handlesClass(Type t, boolean empty) { return EnumSet.noneOf(Phase.class); }
    public EnumSet<Phase> handlesClass(Type t, boolean empty, String reason) {
      return S.contains(t.getClassName()) && reason.equals("classloading") ? EnumSet.of(Phase.AFTER) : EnumSet.noneOf(Phase.class);
    }
  }
}
