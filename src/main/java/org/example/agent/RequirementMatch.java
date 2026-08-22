package org.example.agent;

import java.util.regex.Pattern;

final class RequirementMatch {

    private RequirementMatch() {}

    // Deterministic keyword-in-text match: both sides are normalized the same way (separators
    // collapsed to spaces, so "Node.js" / "CI/CD" / "Kubernetes-based" all line up), then checked
    // with alphanumeric word boundaries so "Java" doesn't false-positive inside "JavaScript".
    // Multi-word keywords fall back to a token-subset match (all words present, any order/position)
    // when the exact phrase isn't found, so e.g. keyword "distributed systems" still matches a
    // bullet like "built systems distributed across regions" instead of requiring adjacency.
    static boolean matches(String text, String keyword) {
        if (text == null || keyword == null) return false;
        String normalizedKeyword = normalize(keyword);
        if (normalizedKeyword.isEmpty()) return false;
        String normalizedText = normalize(text);
        if (containsWord(normalizedText, normalizedKeyword)) return true;
        String[] words = normalizedKeyword.split(" ");
        if (words.length <= 1) return false;
        for (String word : words) {
            if (!containsWord(normalizedText, word)) return false;
        }
        return true;
    }

    private static boolean containsWord(String normalizedText, String phrase) {
        return Pattern.compile("(?<![a-z0-9])" + Pattern.quote(phrase) + "(?![a-z0-9])")
                .matcher(normalizedText)
                .find();
    }

    private static String normalize(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toLowerCase().toCharArray()) {
            sb.append(Character.isLetterOrDigit(c) || c == '+' || c == '#' ? c : ' ');
        }
        return sb.toString().trim().replaceAll("\\s+", " ");
    }
}
