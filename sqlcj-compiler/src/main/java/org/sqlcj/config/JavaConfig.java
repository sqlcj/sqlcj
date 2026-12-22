package org.sqlcj.config;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * What a configuration states about its generated Java.
 *
 * @param out the directory every generated file is written below
 * @param packageName the Java package of every entry that states none itself
 * @param overrides the type overrides every entry generates with, which is empty
 *     when the field states none
 */
public record JavaConfig(
    String out,
    @JsonProperty("package") String packageName,
    List<OverrideConfig> overrides
) {

    public JavaConfig {
        overrides = overrides == null ? List.of() : overrides;
    }

    /** A configuration that overrides no type. */
    public JavaConfig(String out, String packageName) {
        this(out, packageName, List.of());
    }
}
