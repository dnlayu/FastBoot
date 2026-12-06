// Test stand-in for FML 10-12's AccessTransformerService: the same engine field (private final,
// type AccessTransformerEngine) and the same handlesClass / processClass calls on it
// (FML 12.0.12 AccessTransformerService.java; FML 10.0.32-11.0.16 are identical apart from runsBefore).
package net.neoforged.fml.common.asm;

import net.neoforged.accesstransformer.api.AccessTransformerEngine;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

public class AccessTransformerService {
    private final AccessTransformerEngine engine;

    public AccessTransformerService(AccessTransformerEngine engine) {
        this.engine = engine;
    }

    public boolean handlesClass(Type type, boolean empty) {
        return !empty && engine.getTargets().contains(type);
    }

    public boolean processClass(ClassNode node, Type type) {
        return engine.transform(node, type);
    }
}
