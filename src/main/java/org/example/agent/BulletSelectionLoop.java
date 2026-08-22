package org.example.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import org.example.config.AppConfig;
import org.example.llm.LlmClient;
import org.example.llm.JsonUtil;
import org.example.model.EmploymentEntry;
import org.example.model.JobRequirement;
import org.example.model.TailoredEntry;

import java.util.*;
import java.util.stream.Collectors;

public class BulletSelectionLoop {

    private record BulletScore(int index, int score, String rewritten, List<Integer> covers) {}

    private final LlmClient claude;
    private final BulletModifier modifier;

    // LLM-asserted requirement coverage, keyed by final (post-rewrite) bullet text, accumulated
    // across every select() call this instance handles in a run (one instance per ResumeAgent.tailor()
    // call, reused across all employers) — CoverageReport unions this with the deterministic
    // RequirementMatch check so semantic matches missed by literal keyword search still show up.
    private final Map<String, List<JobRequirement>> llmAssertedCoverage = new LinkedHashMap<>();

    public BulletSelectionLoop(LlmClient claude) {
        this.claude = claude;
        this.modifier = new BulletModifier(claude);
    }

    public Map<String, List<JobRequirement>> llmAssertedCoverage() {
        return llmAssertedCoverage;
    }

    // `alreadyCovered` holds requirements a previous employer's bullets already naturally cover,
    // so this employer's budget isn't wasted re-claiming a slot for the same skill — leaving more
    // room for requirements only this employer's bullets can address.
    public TailoredEntry select(EmploymentEntry entry, List<JobRequirement> requirements,
                                 Set<JobRequirement> alreadyCovered) {
        List<String> all = entry.bullets();

        // Tiny employment entries: include everything, but still humanize/simplify each line
        if (all.size() <= 2) {
            String fallbackRequirement = requirements.stream()
                    .filter(r -> r.priority() == JobRequirement.Priority.HIGH)
                    .map(JobRequirement::description)
                    .findFirst()
                    .or(() -> requirements.stream().map(JobRequirement::description).findFirst())
                    .orElse("General role alignment");
            List<String> finalBullets = new ArrayList<>();
            for (String b : all) {
                String rewritten = modifier.modify(fallbackRequirement, b);
                if (rewritten.isBlank()) rewritten = b;
                finalBullets.add(rewritten);
                log("  [KEEP  ] " + preview(rewritten));
            }
            return tailored(entry, finalBullets);
        }

        String firstBullet = all.get(0);

        // LLM #3: score all bullets once — also returns a humanized/simplified rewrite, so no
        // separate LLM call is needed per bullet later.
        List<BulletScore> scores = scoreBullets(entry.companyName(), all, requirements);
        Map<String, Integer> scoreByText = new HashMap<>();
        Map<String, String> rewrittenByText = new HashMap<>();
        Map<String, List<Integer>> coversByText = new HashMap<>();
        for (BulletScore s : scores) {
            if (s.index() < all.size()) {
                scoreByText.put(all.get(s.index()), s.score());
                rewrittenByText.put(all.get(s.index()), s.rewritten());
                coversByText.put(all.get(s.index()), s.covers());
            }
        }

        // Log scores for all bullets
        for (int i = 0; i < all.size(); i++) {
            int score = scoreByText.getOrDefault(all.get(i), 0);
            log("  [score=" + score + "] " + preview(all.get(i)));
        }

        // Deterministic per-bullet requirement coverage (literal keyword match against the actual
        // bullet text), independent of any LLM self-report — see RequirementMatch.
        Map<String, List<JobRequirement>> naturalCovers = new HashMap<>();
        for (String bullet : all) {
            naturalCovers.put(bullet, requirements.stream()
                    .filter(r -> !alreadyCovered.contains(r))
                    .filter(r -> RequirementMatch.matches(bullet, r.keyword()))
                    .toList());
        }

        // LLM-asserted coverage (semantic, from the "covers" field on LLM #3's score-bullets
        // response) — used alongside naturalCovers so a bullet that addresses a requirement in
        // different words than the literal keyword can still claim that requirement's slot.
        Map<String, List<JobRequirement>> llmCovers = new HashMap<>();
        for (String bullet : all) {
            List<Integer> indices = coversByText.getOrDefault(bullet, List.of());
            llmCovers.put(bullet, indices.stream()
                    .filter(i -> i >= 0 && i < requirements.size())
                    .map(requirements::get)
                    .filter(r -> !alreadyCovered.contains(r))
                    .distinct()
                    .toList());
        }

        List<String> selected = new ArrayList<>();
        Set<JobRequirement> locallyCovered = new HashSet<>();

        selected.add(firstBullet);
        locallyCovered.addAll(naturalCovers.getOrDefault(firstBullet, List.of()));
        locallyCovered.addAll(llmCovers.getOrDefault(firstBullet, List.of()));
        log("  [KEEP  ] (always-keep first line) " + preview(firstBullet));

        // Pass 1 — coverage-maximizing: spend one slot per reachable requirement, HIGH before MED
        // before LOW, instead of letting several high-scoring bullets about the same skill crowd
        // out other requirements' only chance at a resume line.
        for (JobRequirement.Priority p : List.of(JobRequirement.Priority.HIGH,
                                                  JobRequirement.Priority.MED,
                                                  JobRequirement.Priority.LOW)) {
            for (JobRequirement req : requirements) {
                if (req.priority() != p) continue;
                if (locallyCovered.contains(req) || alreadyCovered.contains(req)) continue;
                if (selected.size() >= AppConfig.MAX_BULLETS) break;
                String best = all.stream()
                        .filter(b -> !selected.contains(b))
                        .filter(b -> naturalCovers.getOrDefault(b, List.of()).contains(req)
                                  || llmCovers.getOrDefault(b, List.of()).contains(req))
                        .max(Comparator.comparingInt(b -> scoreByText.getOrDefault(b, 0)))
                        .orElse(null);
                if (best != null) {
                    selected.add(best);
                    locallyCovered.addAll(naturalCovers.getOrDefault(best, List.of()));
                    locallyCovered.addAll(llmCovers.getOrDefault(best, List.of()));
                    boolean viaLlmOnly = !naturalCovers.getOrDefault(best, List.of()).contains(req);
                    log("  [COVER ] [" + p + "] " + req.keyword() + (viaLlmOnly ? " (llm)" : "")
                            + " -> " + preview(best));
                }
            }
        }

        // Pass 2 — slack fill: whatever budget remains goes to the highest-scoring leftover
        // bullets, same as before (redundant same-skill bullets can still get in here if there's
        // room, since coverage breadth already had first claim on the budget in pass 1).
        List<String> leftover = all.stream()
                .filter(b -> !selected.contains(b))
                .filter(b -> scoreByText.getOrDefault(b, 0) >= AppConfig.SCORE_THRESHOLD)
                .sorted(Comparator.comparingInt((String b) -> scoreByText.getOrDefault(b, 0)).reversed())
                .toList();
        for (String b : leftover) {
            if (selected.size() >= AppConfig.MAX_BULLETS) break;
            selected.add(b);
            log("  [FILL  ] (score=" + scoreByText.getOrDefault(b, 0) + ") " + preview(b));
        }

        // Pass 3 — minimum-count guarantee: if this employer has at least MIN_BULLETS bullets
        // available but passes 1-2 left it under that floor (too few requirement claims and too
        // few bullets clearing the score threshold), top up with the next-highest-scoring leftover
        // bullets regardless of threshold rather than under-representing the employer.
        if (selected.size() < AppConfig.MIN_BULLETS) {
            List<String> remainder = all.stream()
                    .filter(b -> !selected.contains(b))
                    .sorted(Comparator.comparingInt((String b) -> scoreByText.getOrDefault(b, 0)).reversed())
                    .toList();
            for (String b : remainder) {
                if (selected.size() >= AppConfig.MIN_BULLETS || selected.size() >= AppConfig.MAX_BULLETS) break;
                selected.add(b);
                log("  [MIN-FILL] (score=" + scoreByText.getOrDefault(b, 0) + ") " + preview(b));
            }
        }

        // Apply the humanized/simplified rewrite already returned by LLM #3 to every selected
        // bullet that wasn't already rewritten. LLM #3 only rewrote bullets scoring at/above the
        // threshold (to avoid paying for rewrites of bullets that get discarded) — a bullet can
        // still be selected below that score via the always-keep-first-line rule or the
        // coverage-maximizing pass, so those get a one-off rewrite call here instead of being
        // left un-humanized.
        Map<String, String> modifications = new LinkedHashMap<>();
        for (String original : selected) {
            String rewritten = rewrittenByText.getOrDefault(original, "");
            if (rewritten.isBlank()) {
                String requirement = naturalCovers.getOrDefault(original, List.of()).stream()
                        .findFirst()
                        .map(JobRequirement::description)
                        .orElseGet(() -> requirements.stream()
                                .filter(r -> r.priority() == JobRequirement.Priority.HIGH)
                                .map(JobRequirement::description)
                                .findFirst()
                                .or(() -> requirements.stream().map(JobRequirement::description).findFirst())
                                .orElse("General role alignment"));
                rewritten = modifier.modify(requirement, original);
            }
            if (!rewritten.isBlank() && !rewritten.equals(original)) {
                modifications.put(original, rewritten);
                log("  [SIMPLIFY] " + preview(original));
                log("           → " + preview(rewritten));
            }
        }

        // Preserve original resume order using original bullet identity (no fuzzy text matching
        // needed since `selected` always holds original text regardless of any later rewrite)
        List<String> orderedOriginals = all.stream().filter(selected::contains).toList();

        List<String> finalBullets = new ArrayList<>();
        log("  --- final selection ---");
        for (String original : orderedOriginals) {
            String finalText = modifications.getOrDefault(original, original);
            finalBullets.add(finalText);
            List<JobRequirement> llmReqs = llmCovers.getOrDefault(original, List.of());
            if (!llmReqs.isEmpty()) llmAssertedCoverage.put(finalText, llmReqs);
            log(modifications.containsKey(original)
                    ? "  [MODIFIED] " + preview(original)
                    : "  [KEPT    ] " + preview(original));
        }
        for (String b : all) {
            if (!selected.contains(b)) log("  [SKIPPED ] " + preview(b));
        }

        return tailored(entry, finalBullets);
    }

    // Used by ResumeAgent's resume-wide guarantee pass to force a still-uncovered requirement
    // into an existing bullet after every employer has already had its normal selection pass.
    public String forceInject(String requirement, String bullet) {
        return modifier.modify(requirement, bullet);
    }

    private void log(String msg) {
        System.out.println(msg);
    }

    private String preview(String text) {
        return text.length() > 80 ? text.substring(0, 77) + "..." : text;
    }

    private TailoredEntry tailored(EmploymentEntry e, List<String> bullets) {
        return new TailoredEntry(e.companyName(), e.title(), e.startDate(), e.endDate(), bullets, e.technologies());
    }

    private List<BulletScore> scoreBullets(String company, List<String> bullets,
                                            List<JobRequirement> requirements) {
        String raw = claude.call(PromptTemplates.SYSTEM_JSON,
                                 PromptTemplates.requirementsBlock(requirements),
                                 PromptTemplates.scoreBullets(company, bullets, AppConfig.SCORE_THRESHOLD));
        String json = JsonUtil.stripFences(raw);
        logLlm("LLM #3 score-bullets (" + company + ")", json);
        try {
            List<Map<String, Object>> items = JsonUtil.parse(json, new TypeReference<>() {});
            if (items == null) {
                System.err.println("[warn] bullet scoring returned null for " + company + "; raw: " + json);
                return List.of();
            }
            List<BulletScore> result = new ArrayList<>();
            for (Map<String, Object> m : items) {
                if (m == null) continue;
                int index = ((Number) m.getOrDefault("index", 0)).intValue();
                int score = ((Number) m.getOrDefault("score", 0)).intValue();
                Object rewrittenObj = m.get("rewritten");
                String rewritten = rewrittenObj != null ? rewrittenObj.toString() : "";
                List<Integer> covers = new ArrayList<>();
                Object coversObj = m.get("covers");
                if (coversObj instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Number n) covers.add(n.intValue());
                    }
                }
                result.add(new BulletScore(index, score, rewritten, covers));
            }
            return result;
        } catch (Exception e) {
            System.err.println("[warn] bullet scoring parse error for " + company + ": " + e.getMessage());
            System.err.println("       raw response: " + json);
            return List.of();
        }
    }

    private void logLlm(String label, String response) {
        System.out.println("\n  ┌─ " + label);
        for (String line : response.lines().toList()) {
            System.out.println("  │ " + line);
        }
        System.out.println("  └─────");
    }
}
