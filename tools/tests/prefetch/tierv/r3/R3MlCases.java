package r3;
import java.nio.file.Path;
import java.util.*;
import cpw.mods.modlauncher.serviceapi.ILaunchPluginService;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

/** R3: ML extra-plugin dispatch mismatch that plain javac code produces (no crafted bytecode). */
public final class R3MlCases {
  public static volatile boolean FLAG = false;
  public static class R8Base implements ILaunchPluginService {
    public String name() { return "r3_r8"; }
    // ModLauncher calls this 3-argument form (LaunchPluginHandler.computeLaunchPluginTransformerSet)
    public EnumSet<Phase> handlesClass(Type t, boolean empty, String reason) {
      return FLAG && t.getClassName().equals("net.minecraft.client.gui.Font") ? EnumSet.of(Phase.AFTER) : EnumSet.noneOf(Phase.class);
    }
    public EnumSet<Phase> handlesClass(Type t, boolean empty) { return EnumSet.noneOf(Phase.class); }
    public boolean processClass(Phase p, ClassNode n, Type t) { return false; }
  }
  /** Overrides only the 2-argument form; dispatch of the 3-argument call still reaches R8Base's impure override. */
  public static final class R8Sub extends R8Base {
    @Override public EnumSet<Phase> handlesClass(Type t, boolean empty) { return EnumSet.noneOf(Phase.class); }
  }
}
