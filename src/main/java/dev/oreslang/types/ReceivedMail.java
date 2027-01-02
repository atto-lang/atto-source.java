package dev.oreslang.types;

import dev.oreslang.ast.Ast;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * A receive owns the object in its message. For the ownership check, {@code mail.value}
 * is then a local variable of its own: it can be read, lent and moved once, and a branch,
 * a loop, a {@code try} and a closure treat it like any other local. The sender and the
 * number of the message stay readable after the object has moved.
 *
 * <p>Only the checker sees this form. The program that runs is not changed.</p>
 */
final class ReceivedMail {
    private static final Set<String> ABOUT_THE_MESSAGE = Set.of("sequence", "recipient", "sender");

    private final String mail;
    private final BiConsumer<Object, Object> rebuilt;

    private ReceivedMail(String mail, BiConsumer<Object, Object> rebuilt) {
        this.mail = mail;
        this.rebuilt = rebuilt;
    }

    /** No source name holds a dot, so this cannot be the name of another local. */
    static String payloadOf(String mail) { return mail + ".value"; }

    /** Whether {@code node} moves the payload of {@code mail} out with {@code take!}. */
    static boolean takes(Object node, String mail) {
        if (node instanceof Ast.RuntimeCallExpr taken && taken.operation().equals("take")
                && taken.arguments().size() == 1 && isPayload(taken.arguments().getFirst(), mail)) return true;
        for (Object child : dev.oreslang.ast.SealedActorState.children(node)) if (takes(child, mail)) return true;
        return false;
    }

    private static boolean isPayload(Object node, String mail) {
        return node instanceof Ast.MemberExpr member && member.member().equals("value")
                && member.receiver() instanceof Ast.NameExpr name && name.name().equals(mail);
    }

    /** {@code body} with the payload as a local; {@code rebuilt} gets each node that changed and its new form. */
    @SuppressWarnings("unchecked")
    static List<Ast.Stmt> asLocal(List<Ast.Stmt> body, String mail, BiConsumer<Object, Object> rebuilt) {
        return (List<Ast.Stmt>) new ReceivedMail(mail, rebuilt).rewrite(body);
    }

    private Object rewrite(Object node) {
        if (node instanceof List<?> list) {
            List<Object> items = new ArrayList<>(list.size());
            boolean changed = false;
            for (Object item : list) {
                Object next = rewrite(item);
                changed |= next != item;
                items.add(next);
            }
            return changed ? java.util.Collections.unmodifiableList(items) : list;
        }
        if (!(node instanceof Record record) || !node.getClass().getName().startsWith("dev.oreslang.ast.")) return node;
        if (isPayload(node, mail)) return new Ast.NameExpr(payloadOf(mail));
        if (node instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr name
                && name.name().equals(mail) && ABOUT_THE_MESSAGE.contains(member.member())) return node;
        if (node instanceof Ast.NameExpr name && (name.name().equals(mail) || name.name().equals("arguments")))
            throw OwnershipChecker.unsupportedMailUse("'" + name.name()
                    + "' cannot be used as a whole here, because the message owns an object; use " + mail + ".value");
        if (node instanceof Ast.TaskExpr && rewritten(record) != node)
            throw OwnershipChecker.unsupportedMailUse("a task cannot use " + mail
                    + ".value; first write 'val message = take! " + mail + ".value;' and use that");
        return rewritten(record);
    }

    private Object rewritten(Record node) {
        RecordComponent[] components = node.getClass().getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        boolean changed = false;
        try {
            for (int i = 0; i < components.length; i++) {
                types[i] = components[i].getType();
                Object value = components[i].getAccessor().invoke(node);
                values[i] = rewrite(value);
                changed |= values[i] != value;
            }
            if (!changed) return node;
            Object next = node.getClass().getDeclaredConstructor(types).newInstance(values);
            rebuilt.accept(node, next);
            return next;
        } catch (InvocationTargetException refused) {
            if (refused.getCause() instanceof RuntimeException cause) throw cause;
            throw new IllegalStateException(refused);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
