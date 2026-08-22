package org.example.agent;

import org.example.llm.LlmClient;
import org.example.llm.LlmClientFactory;
import org.example.model.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ResumeAgent {

    public record TailoringResult(TailoredResume resume, String coverageReport) {}

    private final LlmClient claude;
    private final RequirementExtractor extractor;
    private final SummaryTailor summaryTailor;
    private final CompetencyReorderer reorderer;
    private final BulletSelectionLoop bulletLoop;

    public ResumeAgent() {
        this.claude        = LlmClientFactory.create();
        this.extractor     = new RequirementExtractor(claude);
        this.summaryTailor = new SummaryTailor(claude);
        this.reorderer     = new CompetencyReorderer();
        this.bulletLoop    = new BulletSelectionLoop(claude);
    }

    public TailoringResult tailor(Resume resume, String jdText) {
        System.out.println("[1] Extracting job requirements...");
        List<JobRequirement> requirements = extractor.extract(jdText);
        System.out.println("    Found " + requirements.size() + " requirements ("
                + requirements.stream().filter(r -> r.priority() == JobRequirement.Priority.HIGH).count()
                + " HIGH)");

        String tailoredSummary;
        if (resume.summary() == null || resume.summary().isBlank()) {
            System.out.println("\n[2] No professional summary in resume — skipping.");
            tailoredSummary = "";
        } else {
            System.out.println("\n[2] Tailoring professional summary...");
            tailoredSummary = summaryTailor.tailor(resume.summary(), requirements);
        }

        List<CompetencyCategory> orderedCategories;
        if (resume.competencies().isEmpty()) {
            System.out.println("\n[3] No core competencies in resume — skipping.");
            orderedCategories = List.of();
        } else {
            System.out.println("\n[3] Reordering core competencies...");
            orderedCategories = reorderer.reorderAndFilter(requirements, resume.competencies());
        }

        System.out.println("\n[4] Selecting bullets per employer...");
        List<TailoredEntry> entries = new ArrayList<>();
        // Requirements a resume line already naturally covers, accumulated across employers so
        // a later employer doesn't spend its budget re-claiming a skill an earlier one already
        // addressed.
        Set<JobRequirement> covered = new HashSet<>();
        for (EmploymentEntry emp : resume.employments()) {
            System.out.println("\n  -- " + emp.companyName()
                    + " (" + emp.bullets().size() + " bullets)");
            TailoredEntry entry = bulletLoop.select(emp, requirements, covered);
            System.out.println("  Selected: " + entry.selectedBullets().size() + " bullets");
            entries.add(entry);
            for (String bullet : entry.selectedBullets()) {
                for (JobRequirement r : requirements) {
                    if (covered.contains(r)) continue;
                    if (RequirementMatch.matches(bullet, r.keyword())
                            || bulletLoop.llmAssertedCoverage().getOrDefault(bullet, List.of()).contains(r)) {
                        covered.add(r);
                    }
                }
            }
        }

        forceRemainingCoverage(requirements, entries, covered);

        Map<String, List<String>> bulletsByCompany = new LinkedHashMap<>();
        for (TailoredEntry e : entries) bulletsByCompany.put(e.companyName(), e.selectedBullets());

        TailoredResume resumeResult =
                new TailoredResume(tailoredSummary, orderedCategories, entries, resume.competenciesAtEnd());
        String coverageReport = CoverageReport.build(requirements, bulletsByCompany, bulletLoop.llmAssertedCoverage());
        return new TailoringResult(resumeResult, coverageReport);
    }

    // Resume-wide guarantee pass: a requirement might only be naturally coverable by a bullet
    // that lives in a *different* employer entry than the one being processed, so this has to run
    // after every employer's own selection, with full visibility across the whole resume. For
    // every requirement still uncovered (HIGH first, then MED, then LOW), force it into an
    // existing bullet by rewriting that bullet to weave the requirement in — same technique as
    // the per-employer humanize rewrite, just guaranteed to run for every remaining gap rather
    // than giving up after a fixed number of attempts.
    private void forceRemainingCoverage(List<JobRequirement> requirements, List<TailoredEntry> entries,
                                         Set<JobRequirement> covered) {
        List<JobRequirement> stillUncovered = requirements.stream()
                .filter(r -> !covered.contains(r))
                .sorted(Comparator.comparingInt(r -> r.priority().ordinal()))
                .toList();
        if (stillUncovered.isEmpty()) return;

        System.out.println("\n[5] Forcing remaining job requirements into the resume...");

        // Host bullets to rewrite into, skipping each entry's anchor (first) bullet when the
        // entry has more than one, so gap-filling never touches the line that's always kept as-is.
        record Host(int entryIndex, int bulletIndex) {}
        List<Host> hosts = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            List<String> bullets = entries.get(i).selectedBullets();
            for (int j = 0; j < bullets.size(); j++) {
                if (j == 0 && bullets.size() > 1) continue;
                hosts.add(new Host(i, j));
            }
        }

        int hostCursor = 0;
        for (JobRequirement req : stillUncovered) {
            if (hosts.isEmpty()) {
                System.out.println("    [warn] no bullet available to force-cover: " + req.keyword());
                continue;
            }
            Host host = hosts.get(hostCursor % hosts.size());
            hostCursor++;
            TailoredEntry hostEntry = entries.get(host.entryIndex());
            List<String> bullets = new ArrayList<>(hostEntry.selectedBullets());
            String original = bullets.get(host.bulletIndex());
            String rewritten = bulletLoop.forceInject(req.description(), original);
            if (!rewritten.isBlank() && !rewritten.equals(original)) {
                bullets.set(host.bulletIndex(), rewritten);
                entries.set(host.entryIndex(), new TailoredEntry(hostEntry.companyName(), hostEntry.title(),
                        hostEntry.startDate(), hostEntry.endDate(), bullets, hostEntry.technologies()));
                covered.add(req);
                System.out.println("    [FORCED] [" + req.priority() + "] " + req.keyword()
                        + " -> " + hostEntry.companyName());
            } else {
                System.out.println("    [warn] could not weave in: " + req.keyword());
            }
        }
    }
}
