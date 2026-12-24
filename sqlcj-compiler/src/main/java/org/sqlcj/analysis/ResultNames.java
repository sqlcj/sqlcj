package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.A_ArrayExpr;
import org.sqlcj.pgparser.nodes.A_Const;
import org.sqlcj.pgparser.nodes.A_Expr;
import org.sqlcj.pgparser.nodes.A_Expr_Kind;
import org.sqlcj.pgparser.nodes.A_Indirection;
import org.sqlcj.pgparser.nodes.BoolExpr;
import org.sqlcj.pgparser.nodes.BooleanTest;
import org.sqlcj.pgparser.nodes.CaseExpr;
import org.sqlcj.pgparser.nodes.CoalesceExpr;
import org.sqlcj.pgparser.nodes.CollateClause;
import org.sqlcj.pgparser.nodes.ColumnRef;
import org.sqlcj.pgparser.nodes.FuncCall;
import org.sqlcj.pgparser.nodes.GroupingFunc;
import org.sqlcj.pgparser.nodes.JsonArrayAgg;
import org.sqlcj.pgparser.nodes.JsonArrayConstructor;
import org.sqlcj.pgparser.nodes.JsonArrayQueryConstructor;
import org.sqlcj.pgparser.nodes.JsonIsPredicate;
import org.sqlcj.pgparser.nodes.JsonObjectAgg;
import org.sqlcj.pgparser.nodes.JsonObjectConstructor;
import org.sqlcj.pgparser.nodes.MinMaxExpr;
import org.sqlcj.pgparser.nodes.MinMaxOp;
import org.sqlcj.pgparser.nodes.Node;
import org.sqlcj.pgparser.nodes.NullTest;
import org.sqlcj.pgparser.nodes.ParamRef;
import org.sqlcj.pgparser.nodes.RowExpr;
import org.sqlcj.pgparser.nodes.SQLValueFunction;
import org.sqlcj.pgparser.nodes.SelectStmt;
import org.sqlcj.pgparser.nodes.StringValue;
import org.sqlcj.pgparser.nodes.SubLink;
import org.sqlcj.pgparser.nodes.TypeCast;
import org.sqlcj.pgparser.nodes.XmlExpr;
import org.sqlcj.pgparser.nodes.XmlSerialize;

import java.util.List;
import java.util.function.Function;

/**
 * The name PostgreSQL gives a result column whose select item writes no alias,
 * as its {@code FigureColname} states it.
 */
final class ResultNames {

    /** The name of a result column PostgreSQL finds no name for. */
    static final String UNNAMED = "?column?";

    /** An expression PostgreSQL names nothing after. */
    private static final Named NONE = new Named(null, false);

    /** The name of the first result column of a checked subquery, if known. */
    private final Function<SelectStmt, String> firstResultName;

    ResultNames(Function<SelectStmt, String> firstResultName) {
        this.firstResultName = firstResultName;
    }

    /**
     * The name of one unaliased item, and {@code null} for an expression this
     * class does not know the name of.
     */
    String of(Node expression) {
        Named named = named(expression);

        if (named == null) {
            return null;
        }

        return named.name() == null
            ? UNNAMED
            : named.name();
    }

    /**
     * One name and whether it is the expression's own. A cast and a
     * {@code CASE} give theirs only where the expression inside has none of its
     * own.
     */
    private record Named(String name, boolean own) {
    }

    private Named named(Node node) {
        if (node instanceof ColumnRef reference) {
            return last(reference.fields());
        }

        if (node instanceof A_Indirection indirection) {
            Named field = last(indirection.indirection());

            return field == NONE
                ? named(indirection.arg())
                : field;
        }

        if (node instanceof FuncCall call) {
            return last(call.funcname());
        }

        if (node instanceof TypeCast cast) {
            return orElse(
                named(cast.arg()),
                cast.typeName() == null
                    ? null
                    : last(cast.typeName().names()).name()
            );
        }

        if (node instanceof CollateClause collate) {
            return named(collate.arg());
        }

        if (node instanceof CaseExpr cased) {
            return orElse(
                cased.defresult() == null
                    ? NONE
                    : named(cased.defresult()),
                "case"
            );
        }

        if (node instanceof SubLink subquery) {
            return subquery(subquery);
        }

        if (node instanceof A_Expr expression) {
            return expression.kind() == A_Expr_Kind.AEXPR_NULLIF
                ? own("nullif")
                : NONE;
        }

        if (node instanceof MinMaxExpr choice) {
            return own(
                choice.op() == MinMaxOp.IS_GREATEST
                    ? "greatest"
                    : "least"
            );
        }

        if (node instanceof SQLValueFunction value) {
            return valueFunction(value);
        }

        if (node instanceof CoalesceExpr) {
            return own("coalesce");
        }

        if (node instanceof A_ArrayExpr) {
            return own("array");
        }

        if (node instanceof RowExpr) {
            return own("row");
        }

        if (node instanceof GroupingFunc) {
            return own("grouping");
        }

        if (node instanceof XmlExpr xml) {
            return xmlFunction(xml);
        }

        if (node instanceof XmlSerialize) {
            return own("xmlserialize");
        }

        if (node instanceof JsonObjectConstructor) {
            return own("json_object");
        }

        if (node instanceof JsonArrayConstructor || node instanceof JsonArrayQueryConstructor) {
            return own("json_array");
        }

        if (node instanceof JsonObjectAgg) {
            return own("json_objectagg");
        }

        if (node instanceof JsonArrayAgg) {
            return own("json_arrayagg");
        }

        return node instanceof A_Const
            || node instanceof ParamRef
            || node instanceof BoolExpr
            || node instanceof NullTest
            || node instanceof BooleanTest
            || node instanceof JsonIsPredicate
                ? NONE
                : null;
    }

    private Named subquery(SubLink subquery) {
        return switch (subquery.subLinkType()) {
            case EXISTS_SUBLINK -> own("exists");
            case ARRAY_SUBLINK -> own("array");
            case ANY_SUBLINK, ALL_SUBLINK -> NONE;
            case EXPR_SUBLINK -> {
                String name = subquery.subselect() instanceof SelectStmt select
                    ? firstResultName.apply(select)
                    : null;

                yield name == null
                    ? null
                    : own(name);
            }
            default -> null;
        };
    }

    private Named valueFunction(SQLValueFunction value) {
        return switch (value.op()) {
            case SVFOP_CURRENT_DATE -> own("current_date");
            case SVFOP_CURRENT_TIME, SVFOP_CURRENT_TIME_N -> own("current_time");
            case SVFOP_CURRENT_TIMESTAMP, SVFOP_CURRENT_TIMESTAMP_N -> own("current_timestamp");
            case SVFOP_LOCALTIME, SVFOP_LOCALTIME_N -> own("localtime");
            case SVFOP_LOCALTIMESTAMP, SVFOP_LOCALTIMESTAMP_N -> own("localtimestamp");
            case SVFOP_CURRENT_ROLE -> own("current_role");
            case SVFOP_CURRENT_USER -> own("current_user");
            case SVFOP_USER -> own("user");
            case SVFOP_SESSION_USER -> own("session_user");
            case SVFOP_CURRENT_CATALOG -> own("current_catalog");
            case SVFOP_CURRENT_SCHEMA -> own("current_schema");
            default -> null;
        };
    }

    private Named xmlFunction(XmlExpr xml) {
        return switch (xml.op()) {
            case IS_XMLCONCAT -> own("xmlconcat");
            case IS_XMLELEMENT -> own("xmlelement");
            case IS_XMLFOREST -> own("xmlforest");
            case IS_XMLPARSE -> own("xmlparse");
            case IS_XMLPI -> own("xmlpi");
            case IS_XMLROOT -> own("xmlroot");
            case IS_DOCUMENT -> NONE;
            default -> null;
        };
    }

    private static Named own(String name) {
        return new Named(name, true);
    }

    /** The name inside where it is the expression's own, and else the fallback. */
    private static Named orElse(Named inside, String fallback) {
        return inside == null || inside.own() || fallback == null
            ? inside
            : new Named(fallback, false);
    }

    /** The last name of one list, which a star and a subscript are not. */
    private static Named last(List<Node> parts) {
        for (int index = parts.size() - 1; index >= 0; index--) {
            if (parts.get(index) instanceof StringValue name) {
                return own(name.sval());
            }
        }

        return NONE;
    }
}
