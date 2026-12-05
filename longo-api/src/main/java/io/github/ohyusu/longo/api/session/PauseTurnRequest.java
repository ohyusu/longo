package io.github.ohyusu.longo.api.session;

import java.util.Objects;

/**
 * Requests one USER pause cause with exact bounded audit text; the reason grants no authority.
 *
 * @param reason exact audit text containing one to 512 valid Unicode scalars
 */
public record PauseTurnRequest(String reason) {
    /**
     * Validates the audit text without trimming, normalizing or interpreting it as authority.
     *
     * @param reason exact text containing one to 512 valid Unicode scalars
     */
    public PauseTurnRequest {
        Objects.requireNonNull(reason, "reason");
        int count = reason.codePointCount(0, reason.length());
        if (count < 1 || count > 512) throw new IllegalArgumentException("Pause reason must contain 1..512 Unicode scalars");
        for (int i = 0; i < reason.length(); i++) {
            char c = reason.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i == reason.length() || !Character.isLowSurrogate(reason.charAt(i))) throw new IllegalArgumentException("Invalid pause reason Unicode");
            } else if (Character.isLowSurrogate(c)) throw new IllegalArgumentException("Invalid pause reason Unicode");
        }
    }
    @Override public String toString() { return "PauseTurnRequest[redacted]"; }
}
