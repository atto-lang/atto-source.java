package dev.oreslang.nodes;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.source.Source;
import dev.oreslang.OresLanguage;
import dev.oreslang.runtime.OresContext;
import dev.oreslang.runtime.OresNull;

/**
 * Adapts internal evaluator values to values that are legal at the polyglot
 * guest/host boundary. Internal void/null is represented by OresNull externally.
 */
public final class OresInteropRootNode extends RootNode {
    private final String codeUnitId;
    private final Source source;
    @Child private DirectCallNode delegate;

    public OresInteropRootNode(OresLanguage language, RootCallTarget delegateTarget,
                               String codeUnitId, Source source) {
        super(language);
        this.codeUnitId = codeUnitId;
        this.source = source;
        this.delegate = DirectCallNode.create(delegateTarget);
    }

    @Override
    public String getName() {
        return "ores-polyglot-eval";
    }

    @Override
    public boolean isInternal() {
        return true;
    }

    @Override
    public Object execute(VirtualFrame frame) {
        Object[] arguments = frame.getArguments();
        RootCallTarget own = (RootCallTarget) delegate.getCallTarget();
        RootCallTarget first = OresContext.get(this).firstProgram(codeUnitId, source, own);
        Object value = first == own ? delegate.call(arguments) : callAgain(first, arguments);
        return value == null ? OresNull.INSTANCE : value;
    }

    @TruffleBoundary
    private Object callAgain(RootCallTarget first, Object[] arguments) { return first.call(this, arguments); }
}
