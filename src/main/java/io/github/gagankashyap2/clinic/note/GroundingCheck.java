package io.github.gagankashyap2.clinic.note;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Lists the numbers and significant words of a summary that the note does not contain. A number keeps its
 * comparator, sign, leading dot and percent sign. It compares vocabulary only, so it cannot see omissions, a
 * dropped negation, values that changed places or instructions that reuse the note's words.
 */
final class GroundingCheck {

    // A number such as "<5", "-2", ".5" or "40 %" (a hyphen after a letter or digit is not a sign), or a word.
    private static final Pattern TOKEN = unicode("(?:[<>≤≥]=?[ \\t]*)?(?:(?<![\\p{L}\\d.])[+\\-−±])?"
            + "(?:\\d+(?:[.,]\\d+)*|(?<![\\p{L}\\d.])\\.\\d+)(?:[ \\t]*%)?"
            + "|[\\p{L}\\p{M}]+(?:['’][\\p{L}\\p{M}]+)*");
    // A result written after its name: "HIV -", "HIV: +", "O(-)". A dash before more text is punctuation.
    private static final Pattern RESULT = unicode("([\\p{L}\\p{M}\\d]+)[ \\t]*[:=]?[ \\t]*\\(?"
            + "(\\+(?![ \\t]*\\d)|[-−](?![ \\t]*[\\p{L}\\d]))");
    private static final Pattern RESULT_ABBREVIATION = unicode("([+\\-−])ve\\b");
    // A capital A after a word names something, as in "hepatitis A"; it is not the article.
    private static final Pattern DESIGNATION = unicode("([\\p{L}\\p{M}]+)[ \\t]+A\\b");
    private static final Pattern POSSESSIVE = Pattern.compile("['’]s$");

    // Grammar and summary framing. Left out on purpose, because changing them changes the meaning: negations,
    // he and she, and tenses such as has and had.
    private static final Set<String> INSIGNIFICANT = Set.of("a", "also", "an", "and", "as", "at", "be", "being",
            "but", "by", "for", "from", "in", "it", "its", "note", "of", "on", "or", "patient", "reported",
            "reports", "stated", "states", "summary", "that", "the", "their", "these", "they", "this", "those",
            "to", "which", "who", "with");

    private GroundingCheck() {
    }

    static List<String> unsupported(String note, String summary) {
        Set<String> known = tokens(note).collect(Collectors.toSet());
        return tokens(summary)
                .filter(token -> !INSIGNIFICANT.contains(token) && !known.contains(token))
                .distinct()
                .toList();
    }

    private static Stream<String> tokens(String text) {
        String normalized = RESULT_ABBREVIATION.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC))
                .replaceAll("$1");
        String lower = normalized.toLowerCase(Locale.ROOT);
        Stream<String> words = TOKEN.matcher(lower).results()
                .map(MatchResult::group)
                .map(token -> token.replaceAll("[ \\t]", "").replace('−', '-'))
                .map(token -> POSSESSIVE.matcher(token).replaceFirst(""));
        Stream<String> results = RESULT.matcher(lower).results()
                .map(match -> match.group(1) + match.group(2).replace('−', '-'));
        Stream<String> designations = DESIGNATION.matcher(normalized).results()
                .map(match -> match.group(1).toLowerCase(Locale.ROOT) + " a");
        return Stream.of(words, results, designations).flatMap(found -> found);
    }

    private static Pattern unicode(String regex) {
        return Pattern.compile(regex, Pattern.UNICODE_CHARACTER_CLASS);
    }
}
