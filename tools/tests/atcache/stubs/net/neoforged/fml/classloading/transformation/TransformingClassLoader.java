// Test stand-in: FML 10-12's TransformingClassLoader holds a private final ClassTransformer.
package net.neoforged.fml.classloading.transformation;

public final class TransformingClassLoader extends ClassLoader {
    private final ClassTransformer classTransformer;

    public TransformingClassLoader(ClassTransformer classTransformer, ClassLoader parent) {
        super(parent);
        this.classTransformer = classTransformer;
    }
}
