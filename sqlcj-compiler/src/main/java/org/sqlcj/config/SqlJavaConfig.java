package org.sqlcj.config;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * What one configured query group states about its own generated Java.
 *
 * @param packageName the Java package the group generates into, in place of the
 *     configuration's own {@code java.package}
 */
public record SqlJavaConfig(
    @JsonProperty("package") String packageName
) {
}
