package org.sqlcj.analysis;

import org.sqlcj.pgparser.nodes.Node;

/** The expression one placeholder is compared with, and the level both stand in. */
record ComparedOperand(Node expression, Scope scope) {
}
