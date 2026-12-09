package pt.arquivo.services.solr;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds the queries on the per-capture fields of the pages collection: <code>attributeHashDay</code>,
 * <code>surtDomains</code>, <code>surtTimestampCollection</code> and <code>capturedTimestamps</code>.
 * <p>
 * The format is described in <code>pages/capture-fields-contract.md</code> of arquivo-solr-tools. The indexer
 * (image-and-page-search-indexing) writes the values with the same rules, and both are checked against the same test
 * vectors (<code>capture-fields-test-vectors.json</code>), so a change here must be made there too.
 * <p>
 * An <code>attributeHashDay</code> value is <code>(hash48 &lt;&lt; 16) | day</code> as a signed 64-bit integer, where
 * <code>hash48</code> is the first 48 bits of the SHA-256 of a key ("S:(pt,fccn" for a host and its subdomains,
 * "E:(pt,fccn,)" for exactly a host, "C:AWP12" for a collection) and <code>day</code> is the number of days since
 * 1970-01-01 (UTC). The values of a key on consecutive days are consecutive numbers, so the captures of a key in a time
 * range are one numeric range.
 */
final class CaptureFields {

    /** Days since 1970-01-01 that fit in the 16 bits of an attributeHashDay value. */
    static final int MAX_DAY = (1 << 16) - 1;

    private CaptureFields() {
    }

    /** The first 48 bits of the SHA-256 of the UTF-8 key, big-endian. */
    static long keyHash48(String key) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        long hash = 0;
        for (int i = 0; i < 6; i++) {
            hash = (hash << 8) | (digest[i] & 0xFF);
        }
        return hash;
    }

    /** (hash48 &lt;&lt; 16) | day, a signed 64-bit value (about half of them are negative). */
    static long attributeValue(String key, int day) {
        return (keyHash48(key) << 16) | day;
    }

    /**
     * Days between 1970-01-01 and a timestamp (UTC), which can be negative or more than {@link #MAX_DAY}, in which case
     * no capture of that day has an attributeHashDay value.
     *
     * @param timestamp 14 digits, yyyyMMddHHmmss
     */
    static long dayNumber(String timestamp) {
        try {
            return LocalDate.of(Integer.parseInt(timestamp.substring(0, 4)), Integer.parseInt(timestamp.substring(4, 6)),
                    Integer.parseInt(timestamp.substring(6, 8))).toEpochDay();
        } catch (DateTimeException e) {
            // e.g. 20150231: the closest valid day
            return LocalDate.of(Integer.parseInt(timestamp.substring(0, 4)), Integer.parseInt(timestamp.substring(4, 6)), 1)
                    .plusMonths(1).minusDays(1).toEpochDay();
        }
    }

    /**
     * The Solr clause matching the documents that have a capture of the key between two timestamps.
     *
     * @param key a key, see the class description
     * @param from 14 digit timestamp, or null for no lower bound
     * @param to 14 digit timestamp, or null for no upper bound
     */
    static String attributeRange(String key, String from, String to) {
        long firstDay = from == null ? 0 : Math.max(0, dayNumber(from));
        long lastDay = to == null ? MAX_DAY : Math.min(MAX_DAY, dayNumber(to));
        if (firstDay > lastDay) {
            // the requested days are outside what can be encoded: nothing was indexed there
            return "attributeHashDay:[1 TO 0]";
        }
        return "attributeHashDay:[" + attributeValue(key, (int) firstDay) + " TO " + attributeValue(key, (int) lastDay) + "]";
    }

    /** Characters that are operators of Lucene regular expressions, and "/", which ends one in the query syntax. */
    private static final String REGEX_SPECIALS = "\\.?+*|{}[]()\"~<>#@&/^$";

    /**
     * The Solr clause matching the documents that have a capture of a URL prefix between two timestamps, with the URL
     * and the time of the same capture: surtTimestampCollection values are "&lt;surt&gt; &lt;timestamp&gt;
     * &lt;collection&gt;", so a regular expression that starts with the literal prefix (which Solr turns into a seek in
     * the term dictionary, so it only walks the values that start with the prefix) and has the range of the
     * timestamps in the middle picks them.
     *
     * @param surtPrefix the SURT every URL of the capture starts with, e.g. (pt,sapo,)/some/path
     * @param from 14 digit timestamp, or null for no lower bound
     * @param to 14 digit timestamp, or null for no upper bound
     */
    static String urlPrefixRange(String surtPrefix, String from, String to) {
        StringBuilder regex = new StringBuilder();
        for (char c : surtPrefix.toCharArray()) {
            if (REGEX_SPECIALS.indexOf(c) >= 0) {
                regex.append('\\');
            }
            regex.append(c);
        }
        regex.append("[^ ]* (").append(timestampRangeRegex(from == null ? "00000000000000" : from,
                to == null ? "99999999999999" : to)).append(") .*");
        return "surtTimestampCollection:/" + regex + "/";
    }

    /** A regular expression for the digit strings, all of the same length, from lo to hi (both included, as strings). */
    static String timestampRangeRegex(String lo, String hi) {
        return range(lo, hi);
    }

    private static String range(String lo, String hi) {
        if (lo.isEmpty()) {
            return "";
        }
        if (lo.charAt(0) == hi.charAt(0)) {
            return lo.charAt(0) + range(lo.substring(1), hi.substring(1));
        }
        int rest = lo.length() - 1;
        List<String> alternatives = new ArrayList<>();
        alternatives.add(lo.charAt(0) + atLeast(lo.substring(1)));
        if (hi.charAt(0) - lo.charAt(0) > 1) {
            alternatives.add(digits((char) (lo.charAt(0) + 1), (char) (hi.charAt(0) - 1)) + anyDigits(rest));
        }
        alternatives.add(hi.charAt(0) + atMost(hi.substring(1)));
        return "(" + String.join("|", alternatives) + ")";
    }

    /** The digit strings that are not less than s. */
    private static String atLeast(String s) {
        if (s.isEmpty() || s.matches("0*")) {
            return anyDigits(s.length());
        }
        char d = s.charAt(0);
        String same = d + atLeast(s.substring(1));
        return d == '9' ? same : "(" + same + "|" + digits((char) (d + 1), '9') + anyDigits(s.length() - 1) + ")";
    }

    /** The digit strings that are not more than s. */
    private static String atMost(String s) {
        if (s.isEmpty() || s.matches("9*")) {
            return anyDigits(s.length());
        }
        char d = s.charAt(0);
        String same = d + atMost(s.substring(1));
        return d == '0' ? same : "(" + same + "|" + digits('0', (char) (d - 1)) + anyDigits(s.length() - 1) + ")";
    }

    private static String digits(char first, char last) {
        return first == last ? String.valueOf(first) : "[" + first + "-" + last + "]";
    }

    private static String anyDigits(int count) {
        return count == 0 ? "" : count == 1 ? "[0-9]" : "[0-9]{" + count + "}";
    }

    /** The host section of a SURT: up to and including the first ")". A SURT without it ("(pt,fccn,") is closed with ")". */
    static String hostSurt(String surt) {
        if (!surt.startsWith("(")) {
            return null;
        }
        int closing = surt.indexOf(')');
        if (closing >= 0) {
            return surt.substring(0, closing + 1);
        }
        return surt.endsWith(",") ? surt + ")" : surt + ",)";
    }
}
