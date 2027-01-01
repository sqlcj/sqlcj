package org.sqlcj.analysis;

import java.util.List;
import java.util.Map;

/**
 * The resolved parameter occurrences of one query.
 *
 * @param occurrences  the parameter occurrence of each placeholder
 *                     occurrence the SQL parser reported, in textual order
 * @param writtenTypes the textual positions of the occurrences typed from
 *                     another occurrence, and of those whose own type does not
 *                     read the value as it is bound, in ascending order, which
 *                     are the {@code ?} markers the executable SQL states a
 *                     type at
 * @param textLists    the occurrence of text each list is bound as, by the
 *                     logical parameter number, where its first occurrence has
 *                     another type
 */
record ResolvedOccurrences(
    List<QueryParameter> occurrences,
    List<Integer> writtenTypes,
    Map<Integer, QueryParameter> textLists
) {
}
