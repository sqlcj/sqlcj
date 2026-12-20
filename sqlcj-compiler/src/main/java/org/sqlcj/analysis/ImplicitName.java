package org.sqlcj.analysis;

/**
 * One projected item that took the name PostgreSQL gives its column instead of
 * an alias — a typed aggregate, a catalogue call, or an {@code EXISTS} of a
 * subquery: the {@code name} it took, and {@code rejection}, the diagnostic
 * this item reports where another result column of the same projection already
 * takes that name, which is the item's own and names the alias that fixes it.
 */
record ImplicitName(String name, String rejection) {
}
