package org.sqlcj.sql;

import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.TypeCast;

/**
 * One placeholder of a parsed SQL source, as PostgreSQL's tree states it.
 *
 * <p>An occurrence is syntax, not a type: it reports where a placeholder stands
 * and whether the query casts it, and leaves to semantic analysis which
 * parameter it binds and of which type.
 *
 * <p>PostgreSQL's nodes are records compared by value, so an occurrence is
 * identified by where it stands rather than by the node's own equality; see
 * {@link #location()}.
 *
 * @param placeholder the placeholder PostgreSQL read, which identifies this
 *                    occurrence by its own location
 * @param cast        the cast whose direct operand the placeholder is, which is
 *                    the innermost cast of a chain such as
 *                    {@code :x::text::int}, and {@code null} when the
 *                    placeholder is not cast directly
 * @param enclosing   where the placeholder stands, written as the query writes
 *                    it: the smallest enclosing expression PostgreSQL's tree
 *                    states, on one line, or the keyword of the clause the
 *                    placeholder stands alone in, in upper case
 * @param nullTested  whether the query tests this occurrence for null, which
 *                    gives a {@code null} bound at it a meaning of its own: it
 *                    is the operand of {@code IS [NOT] NULL}, either side of
 *                    {@code IS [NOT] DISTINCT FROM}, or an argument of an
 *                    unqualified {@code COALESCE} or {@code NULLIF}. The
 *                    placeholder itself and a cast chain of it count as that
 *                    operand or argument, while an occurrence inside any other
 *                    expression, such as the {@code lower(:x)} of
 *                    {@code lower(:x) IS NULL}, does not
 * @param call        the call this occurrence is a direct argument of, and
 *                    {@code null} when it is the direct argument of none: a
 *                    cast argument states the argument itself, and a window's
 *                    {@code PARTITION BY} or {@code ORDER BY} expression is no
 *                    argument of the call
 * @param argument    the zero-based position this occurrence takes among the
 *                    arguments its call writes, and {@code -1} when it is the
 *                    direct argument of no call
 */
public record PlaceholderOccurrence(
    ParamRef placeholder,
    TypeCast cast,
    String enclosing,
    boolean nullTested,
    Node call,
    int argument
) {

    /** The position reported for an occurrence that is no call's argument. */
    public static final int NO_ARGUMENT = -1;

    /**
     * Where this occurrence stands, which is the byte offset PostgreSQL read its
     * placeholder at and therefore tells two occurrences of one placeholder
     * apart.
     */
    public int location() {
        return placeholder.location();
    }
}
