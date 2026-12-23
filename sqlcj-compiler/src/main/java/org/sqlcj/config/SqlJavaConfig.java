package org.sqlcj.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * What one configured query group states about its own generated Java.
 *
 * @param packageName the Java package the group generates into, in place of the
 *     configuration's own {@code java.package}
 * @param overrides the type overrides of this group alone, each of which
 *     replaces the configuration's own override of the same type or column, and which is
 *     empty when the field states none
 */
public record SqlJavaConfig(
    @JsonProperty("package") String packageName,
    List<OverrideConfig> overrides
) {

    public SqlJavaConfig {
        overrides = overrides == null ? List.of() : overrides;
    }

    /**
     * A group that overrides no type of its own. A configuration file states a
     * mapping, so a single string is never read through this constructor.
     */
    @JsonCreator(mode = JsonCreator.Mode.DISABLED)
    public SqlJavaConfig(String packageName) {
        this(packageName, List.of());
    }
}
