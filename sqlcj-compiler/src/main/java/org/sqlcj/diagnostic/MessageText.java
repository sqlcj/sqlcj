package org.sqlcj.diagnostic;

/** Text of an input as a diagnostic quotes it. */
public final class MessageText {

    /** More than any quoted name or token needs, and still one readable line. */
    private static final int LONGEST_REASON = 300;

    private MessageText() {
    }

    /**
     * A message on one line, with every control character of the quoted input
     * written as an escape, so that it cannot split or hide the message.
     */
    public static String oneLine(String message) {
        StringBuilder line = new StringBuilder(message.length());

        for (int index = 0; index < message.length(); index++) {
            char character = message.charAt(index);

            switch (character) {
                case '\n' -> line.append("\\n");
                case '\r' -> line.append("\\r");
                case '\t' -> line.append(character);
                default -> {
                    if (Character.isISOControl(character)) {
                        line.append("\\u%04x".formatted((int) character));
                    } else {
                        line.append(character);
                    }
                }
            }
        }

        return line.toString();
    }

    /**
     * The beginning of a reason that quotes the rest of a file, which is what
     * PostgreSQL quotes for a quote or a comment that is never closed.
     */
    public static String shortened(String reason) {
        if (reason.length() <= LONGEST_REASON) {
            return reason;
        }

        int end = Character.isHighSurrogate(reason.charAt(LONGEST_REASON - 1))
            ? LONGEST_REASON - 1
            : LONGEST_REASON;

        return reason.substring(0, end) + "...";
    }
}
