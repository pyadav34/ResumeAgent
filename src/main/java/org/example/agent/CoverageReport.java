package org.example.agent;

import org.example.model.JobRequirement;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class CoverageReport {

    // `llmCoverage` (keyed by final bullet text) holds semantic matches asserted by LLM #3's
    // "covers" field (see BulletSelectionLoop.llmAssertedCoverage()) — unioned here with the
    // deterministic RequirementMatch check so a bullet that addresses a requirement in different
    // wording than the literal keyword still shows up as covered, rather than being reported
    // missing purely because the exact keyword phrase isn't present.
    public static String build(List<JobRequirement> requirements,
                                Map<String, List<String>> bulletsByCompany,
                                Map<String, List<JobRequirement>> llmCoverage) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Job Requirement Coverage Report ===\n\n");

        sb.append("--- Resume Line -> Job Requirement Mapping ---\n\n");
        for (Map.Entry<String, List<String>> company : bulletsByCompany.entrySet()) {
            sb.append("[").append(company.getKey()).append("]\n");
            for (String bullet : company.getValue()) {
                sb.append("  - ").append(bullet).append("\n");
                List<JobRequirement> literalMatched = requirements.stream()
                        .filter(r -> RequirementMatch.matches(bullet, r.keyword()))
                        .toList();
                List<JobRequirement> llmMatched = llmCoverage.getOrDefault(bullet, List.of());
                Set<JobRequirement> matched = new LinkedHashSet<>(literalMatched);
                matched.addAll(llmMatched);
                if (matched.isEmpty()) {
                    sb.append("      covers: (no direct requirement match)\n");
                } else {
                    for (JobRequirement r : matched) {
                        String source = literalMatched.contains(r) && llmMatched.contains(r) ? "literal+llm"
                                : literalMatched.contains(r) ? "literal" : "llm";
                        sb.append("      covers: [").append(r.priority()).append("] ")
                                .append(r.keyword()).append(" (").append(source).append(")\n");
                    }
                }
            }
            sb.append("\n");
        }

        sb.append("--- Missing Job Requirements (not found literally or semantically in any resume line) ---\n\n");
        List<JobRequirement> missing = requirements.stream()
                .filter(r -> !isCovered(r, bulletsByCompany, llmCoverage))
                .toList();
        if (missing.isEmpty()) {
            sb.append("  (none - every job requirement is covered by at least one resume line)\n");
        } else {
            for (JobRequirement r : missing) {
                sb.append("  [").append(r.priority()).append("] ").append(r.keyword())
                        .append(" — ").append(r.description()).append("\n");
            }
        }
        return sb.toString();
    }

    private static boolean isCovered(JobRequirement requirement, Map<String, List<String>> bulletsByCompany,
                                      Map<String, List<JobRequirement>> llmCoverage) {
        for (List<String> bullets : bulletsByCompany.values()) {
            for (String bullet : bullets) {
                if (RequirementMatch.matches(bullet, requirement.keyword())) return true;
                if (llmCoverage.getOrDefault(bullet, List.of()).contains(requirement)) return true;
            }
        }
        return false;
    }
}
