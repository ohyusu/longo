package io.github.ohyusu.longo.appserver.runtime;

/** Bounded, display-safe projection of input text. Never changes the original input. */
record InputPreview(String text, boolean truncated, boolean unsafeCharactersReplaced) {
    static InputPreview from(String value) {
        return from(value, 4_096);
    }

    static InputPreview from(String value, int maxChars) {
        StringBuilder safe = new StringBuilder(Math.min(value.length(), maxChars));
        boolean replaced = false;
        int offset = 0;
        while (offset < value.length() && safe.length() < maxChars) {
            int codePoint = value.codePointAt(offset);
            boolean unsafe = (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || (codePoint != '\n' && codePoint != '\t'
                    && (Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT
                    || Character.getType(codePoint) == Character.LINE_SEPARATOR
                    || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR));
            int projected = unsafe ? 0xfffd : codePoint;
            if (safe.length() + Character.charCount(projected) > maxChars) {
                break;
            }
            safe.appendCodePoint(projected);
            offset += Character.charCount(codePoint);
            replaced |= unsafe;
        }
        return new InputPreview(safe.toString(), offset < value.length(), replaced);
    }
}
