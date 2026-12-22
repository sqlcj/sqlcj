package org.sqlcj.config;

import java.util.List;

public record Config(
    String version,
    List<SqlConfig> sql,
    JavaConfig java
) {

    public static final String VERSION_1 = "1";

    public Config(
        List<SqlConfig> sql,
        JavaConfig java
    ) {
        this(
            VERSION_1,
            sql,
            java
        );
    }

    /**
     * The Java package one entry of this configuration generates into: the
     * package the entry states, or {@code java.package} when it states none.
     */
    public String packageName(SqlConfig entry) {
        return entry.java() == null
            ? java.packageName()
            : entry.java().packageName();
    }
}
