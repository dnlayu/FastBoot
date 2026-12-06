// Test stand-in: FML 10-12 keep the processors in exactly one List field (sortedProcessors).
package net.neoforged.fml.classloading.transformation;

import java.util.List;
import java.util.Set;

public final class ClassProcessorSet {
    private final List<Object> sortedProcessors;
    private final Set<String> generatedPackages = Set.of();

    public ClassProcessorSet(List<Object> processors) {
        this.sortedProcessors = List.copyOf(processors);
    }
}
