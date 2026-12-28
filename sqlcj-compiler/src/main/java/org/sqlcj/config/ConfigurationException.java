package org.sqlcj.config;

import org.sqlcj.diagnostic.MessageText;

/**
 * Signals that a sqlcj configuration file cannot be read or does not satisfy
 * the supported configuration contract.
 */
public class ConfigurationException extends RuntimeException {

    private final int line;

    public ConfigurationException(String message) {
        this(message, 0, null);
    }

    public ConfigurationException(String message, Throwable cause) {
        this(message, 0, cause);
    }

    ConfigurationException(String message, int line, Throwable cause) {
        super(MessageText.oneLine(message), cause);

        this.line = line;
    }

    /**
     * The one-based line of the configuration file the failure belongs to, or
     * {@code 0} when the failure names no line.
     */
    public int line() {
        return line;
    }
}
