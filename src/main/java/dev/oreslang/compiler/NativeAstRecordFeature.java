package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

/** Preserve the AST accessors used by the source ownership and import checks. */
public final class NativeAstRecordFeature implements Feature {
    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        registerAstAccessors(Ast.class);
    }

    private static void registerAstAccessors(Class<?> type) {
        if (type.isRecord()) {
            RuntimeReflection.register(type);
            for (var component : type.getRecordComponents()) {
                RuntimeReflection.register(component.getAccessor());
            }
        }
        for (Class<?> nested : type.getDeclaredClasses()) registerAstAccessors(nested);
    }
}
