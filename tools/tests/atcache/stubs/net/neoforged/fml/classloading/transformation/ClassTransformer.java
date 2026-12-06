// Test stand-in: FML 10-12's ClassTransformer holds the ClassProcessorSet in a private final field.
package net.neoforged.fml.classloading.transformation;

public final class ClassTransformer {
    private final ClassProcessorSet processors;

    public ClassTransformer(ClassProcessorSet processors) {
        this.processors = processors;
    }
}
