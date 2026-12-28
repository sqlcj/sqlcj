package org.sqlcj.sql;

import org.sqlcj.pgparser.nodes.Node;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

/**
 * One walk over the parts of PostgreSQL's parse tree.
 *
 * <p>Every node of the tree is a record whose components are the parts the
 * grammar wrote, so the children of a node are read from its own record
 * components rather than from a list this compiler keeps. A clause no rule of
 * the analysis reads is therefore walked all the same, so the placeholders and
 * the wildcards it writes are still found and still checked.
 *
 * <p>A node is read through its record accessors, which are public methods of a
 * public exported class, so the walk needs no reflective access to a field.
 */
public final class NodeWalk {

    /** The accessors of each node class, read once per class. */
    private static final Map<Class<?>, List<Method>> ACCESSORS = new ConcurrentHashMap<>();

    /** The location accessors of each node class, read once per class. */
    private static final Map<Class<?>, List<Method>> LOCATIONS = new ConcurrentHashMap<>();

    /**
     * The components that state where a node stands, which are the only
     * {@code int} components of the tree that are source locations. Every other
     * one, such as a type's own identifier or a parameter's number, states a
     * value of its own.
     */
    private static final Set<String> LOCATION_NAMES = Set.of(
        "location",
        "listStart",
        "listEnd",
        "rexprListStart",
        "rexprListEnd"
    );

    /**
     * The components that state the bounds of a written list, which PostgreSQL
     * leaves at {@code 0} where the node writes no list at all, rather than at
     * the {@code -1} it leaves an unwritten location at.
     */
    private static final Set<String> LIST_BOUNDS = Set.of(
        "listStart",
        "listEnd",
        "rexprListStart",
        "rexprListEnd"
    );

    private NodeWalk() {
    }

    /**
     * The locations one node states, which are the byte offsets of the text it
     * was read from, with the {@code -1} of a part PostgreSQL synthesized left
     * out.
     */
    static List<Integer> locations(Node node) {
        List<Integer> locations = new ArrayList<>();

        for (Method accessor : locationAccessors(node.getClass())) {
            if (!(read(accessor, node) instanceof Integer location)) {
                continue;
            }

            int least = LIST_BOUNDS.contains(accessor.getName())
                ? 1
                : 0;

            if (location >= least) {
                locations.add(location);
            }
        }

        return locations;
    }

    /**
     * The nodes one node writes directly, in the order its record components
     * state them, a list component's own elements included.
     */
    public static List<Node> children(Node node) {
        List<Node> children = new ArrayList<>();

        for (Method accessor : accessors(node.getClass())) {
            collect(read(accessor, node), children);
        }

        return children;
    }

    /**
     * Walks one node and every node below it in pre-order, handing each to
     * {@code visitor}.
     */
    public static void walk(Node node, java.util.function.Consumer<Node> visitor) {
        visitor.accept(node);

        for (Node child : children(node)) {
            walk(child, visitor);
        }
    }

    /**
     * Whether two nodes are written the same, wherever each of them stands.
     * {@code alternative} decides two nodes that are not.
     */
    public static boolean isSame(Node left, Node right, BiPredicate<Node, Node> alternative) {
        return isWrittenSame(left, right, alternative) || alternative.test(left, right);
    }

    private static boolean isWrittenSame(
        Node left,
        Node right,
        BiPredicate<Node, Node> alternative
    ) {
        if (left.getClass() != right.getClass()) {
            return false;
        }

        RecordComponent[] components = left.getClass().getRecordComponents();

        if (components == null) {
            return left.equals(right);
        }

        for (RecordComponent component : components) {
            if (LOCATION_NAMES.contains(component.getName())) {
                continue;
            }

            Method accessor = component.getAccessor();

            if (!isSameValue(read(accessor, left), read(accessor, right), alternative)) {
                return false;
            }
        }

        return true;
    }

    private static boolean isSameValue(
        Object left,
        Object right,
        BiPredicate<Node, Node> alternative
    ) {
        if (left instanceof Node one && right instanceof Node other) {
            return isSame(one, other, alternative);
        }

        if (!(left instanceof List<?> one) || !(right instanceof List<?> other)) {
            return Objects.equals(left, right);
        }

        if (one.size() != other.size()) {
            return false;
        }

        for (int index = 0; index < one.size(); index++) {
            if (!isSameValue(one.get(index), other.get(index), alternative)) {
                return false;
            }
        }

        return true;
    }

    private static void collect(Object value, List<Node> children) {
        if (value instanceof Node child) {
            children.add(child);

            return;
        }

        if (value instanceof List<?> list) {
            for (Object element : list) {
                collect(element, children);
            }
        }
    }

    /**
     * The accessors of one node class whose component may hold a node, which
     * are the components of a reference type: a primitive and a {@code String}
     * component states a value of its own rather than a part of the tree.
     */
    private static List<Method> accessors(Class<?> type) {
        return ACCESSORS.computeIfAbsent(type, NodeWalk::readAccessors);
    }

    private static List<Method> locationAccessors(Class<?> type) {
        return LOCATIONS.computeIfAbsent(type, NodeWalk::readLocationAccessors);
    }

    private static List<Method> readLocationAccessors(Class<?> type) {
        RecordComponent[] components = type.getRecordComponents();

        if (components == null) {
            return List.of();
        }

        List<Method> accessors = new ArrayList<>();

        for (RecordComponent component : components) {
            if (component.getType() == int.class && LOCATION_NAMES.contains(component.getName())) {
                accessors.add(component.getAccessor());
            }
        }

        return List.copyOf(accessors);
    }

    private static List<Method> readAccessors(Class<?> type) {
        RecordComponent[] components = type.getRecordComponents();

        if (components == null) {
            return List.of();
        }

        List<Method> accessors = new ArrayList<>();

        for (RecordComponent component : components) {
            Class<?> componentType = component.getType();

            if (
                componentType.isPrimitive()
                    || componentType == String.class
                    || componentType.isEnum()
            ) {
                continue;
            }

            accessors.add(component.getAccessor());
        }

        return List.copyOf(accessors);
    }

    private static Object read(Method accessor, Node node) {
        try {
            return accessor.invoke(node);
        } catch (IllegalAccessException | InvocationTargetException failure) {
            throw new IllegalStateException(
                "A node of PostgreSQL's parse tree could not be read: " + accessor,
                failure
            );
        }
    }
}
