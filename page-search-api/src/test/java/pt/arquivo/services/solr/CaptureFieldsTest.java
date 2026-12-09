package pt.arquivo.services.solr;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.Iterator;
import java.util.Map;

import java.util.Random;
import java.util.regex.Pattern;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Checks the key hashes against capture-fields-test-vectors.json, a copy of the vectors in arquivo-solr-tools
 * (pages/capture-fields-test-vectors.json) that the indexer, which writes the attributeHashDay values, also checks.
 */
public class CaptureFieldsTest {

    private static JsonNode vectors() throws Exception {
        try (InputStream in = CaptureFieldsTest.class.getResourceAsStream("/capture-fields-test-vectors.json")) {
            return new ObjectMapper().readTree(in);
        }
    }

    @Test
    public void keyHashesMatchTheVectors() throws Exception {
        boolean negative = false;
        for (JsonNode vector : vectors().get("keyHashes")) {
            String key = vector.get("key").asText();
            assertThat(CaptureFields.keyHash48(key)).as(key).isEqualTo(vector.get("hash48").asLong());
            Iterator<Map.Entry<String, JsonNode>> values = vector.get("values").fields();
            while (values.hasNext()) {
                Map.Entry<String, JsonNode> value = values.next();
                assertThat(Long.toString(CaptureFields.attributeValue(key, Integer.parseInt(value.getKey()))))
                        .as(key + " day " + value.getKey()).isEqualTo(value.getValue().asText());
                negative |= value.getValue().asText().startsWith("-");
            }
        }
        assertThat(negative).as("the vectors include negative values").isTrue();
    }

    @Test
    public void everyCaptureValueIsInTheRangeOfItsKeyAndDay() throws Exception {
        // what the indexer writes for a capture is what the range of the same key, from and to its day, selects
        for (JsonNode capture : vectors().get("captures")) {
            JsonNode values = capture.get("attributeHashDay");
            if (values.size() == 0) {
                continue;
            }
            String timestamp = capture.get("timestamp").asText();
            String collectionRange = CaptureFields.attributeRange("C:" + capture.get("collection").asText(), timestamp, timestamp);
            String expected = values.get(values.size() - 1).asText(); // the collection key is the last one of a capture
            assertThat(collectionRange).as(capture.get("surt").asText()).isEqualTo("attributeHashDay:[" + expected + " TO " + expected + "]");
        }
    }

    @Test
    public void dayNumbersCountDaysSince1970() {
        assertThat(CaptureFields.dayNumber("19700101000000")).isEqualTo(0);
        assertThat(CaptureFields.dayNumber("19700102235959")).isEqualTo(1);
        assertThat(CaptureFields.dayNumber("20150402101530")).isEqualTo(16527);
        assertThat(CaptureFields.dayNumber("21490606235959")).isEqualTo(CaptureFields.MAX_DAY);
    }

    @Test
    public void openEndedRangesCoverTheWholeEncodableTime() {
        assertThat(CaptureFields.attributeRange("C:AWP1", "20150402000000", null)).isEqualTo(
                "attributeHashDay:[" + CaptureFields.attributeValue("C:AWP1", 16527) + " TO "
                        + CaptureFields.attributeValue("C:AWP1", CaptureFields.MAX_DAY) + "]");
        assertThat(CaptureFields.attributeRange("C:AWP1", null, "20150402000000")).isEqualTo(
                "attributeHashDay:[" + CaptureFields.attributeValue("C:AWP1", 0) + " TO "
                        + CaptureFields.attributeValue("C:AWP1", 16527) + "]");
    }

    @Test
    public void aRangeOutsideTheEncodableDaysMatchesNothing() {
        assertThat(CaptureFields.attributeRange("C:AWP1", "21500101000000", null)).isEqualTo("attributeHashDay:[1 TO 0]");
        assertThat(CaptureFields.attributeRange("C:AWP1", null, "19691231000000")).isEqualTo("attributeHashDay:[1 TO 0]");
    }

    @Test
    public void hostSurtClosesTheSurtOfAUrlWithoutAPath() {
        assertThat(CaptureFields.hostSurt("(pt,fccn,)/a/b")).isEqualTo("(pt,fccn,)");
        assertThat(CaptureFields.hostSurt("(pt,fccn,")).isEqualTo("(pt,fccn,)");
        assertThat(CaptureFields.hostSurt("hash:sha1:ABC")).isNull();
    }

    private static String randomTimestamp(Random random) {
        StringBuilder sb = new StringBuilder("19");
        sb.append(random.nextInt(2) == 0 ? "9" : "0").append(random.nextInt(10));
        for (int i = 0; i < 10; i++) {
            sb.append(random.nextInt(10));
        }
        return sb.toString().substring(0, 14);
    }

    @Test
    public void timestampRangeRegexMatchesExactlyTheTimestampsInTheRange() {
        Random random = new Random(42);
        for (int i = 0; i < 400; i++) {
            String a = randomTimestamp(random);
            String b = random.nextInt(4) == 0 ? a.substring(0, 8) + randomTimestamp(random).substring(8) : randomTimestamp(random);
            String lo = a.compareTo(b) <= 0 ? a : b;
            String hi = a.compareTo(b) <= 0 ? b : a;
            Pattern pattern = Pattern.compile(CaptureFields.timestampRangeRegex(lo, hi));
            java.util.List<String> candidates = new java.util.ArrayList<>(java.util.Arrays.asList(lo, hi,
                    Long.toString(Long.parseLong(lo) - 1), Long.toString(Long.parseLong(hi) + 1)));
            for (int j = 0; j < 60; j++) {
                String c = random.nextBoolean() ? randomTimestamp(random)
                        : lo.substring(0, 6 + random.nextInt(6)) + randomTimestamp(random).substring(6 + random.nextInt(1));
                candidates.add(c.substring(0, 14));
            }
            for (String candidate : candidates) {
                assertThat(pattern.matcher(candidate).matches()).as(candidate + " in [" + lo + ", " + hi + "]")
                        .isEqualTo(candidate.compareTo(lo) >= 0 && candidate.compareTo(hi) <= 0);
            }
        }
    }

    @Test
    public void timestampRangeRegexOfOneDayCoversTheWholeDay() {
        Pattern pattern = Pattern.compile(CaptureFields.timestampRangeRegex("20150402000000", "20150402235959"));
        assertThat(pattern.matcher("20150402000000").matches()).isTrue();
        assertThat(pattern.matcher("20150402101530").matches()).isTrue();
        assertThat(pattern.matcher("20150402235959").matches()).isTrue();
        assertThat(pattern.matcher("20150401235959").matches()).isFalse();
        assertThat(pattern.matcher("20150403000000").matches()).isFalse();
    }

    @Test
    public void urlPrefixRangeEscapesTheSurtAndStartsWithIt() {
        String clause = CaptureFields.urlPrefixRange("(pt,sapo,)/some/path?a=b", "20150402000000", "20150402235959");
        assertThat(clause).startsWith("surtTimestampCollection:/\\(pt,sapo,\\)\\/some\\/path\\?a=b[^ ]* (");
        assertThat(clause).endsWith(") .*/");
    }
}
