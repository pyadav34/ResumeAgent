package org.example.agent;

import org.example.llm.LlmClient;

// Shared bullet-rewrite helper: used both for the per-employer humanize/simplify pass in
// BulletSelectionLoop and for ResumeAgent's resume-wide requirement-guarantee pass, so the
// prompt-calling logic isn't duplicated between the two.
public class BulletModifier {

    private final LlmClient claude;

    public BulletModifier(LlmClient claude) {
        this.claude = claude;
    }

    public String modify(String requirement, String bullet) {
        try {
            String result = claude.call(PromptTemplates.SYSTEM_BULLET_MOD,
                                        PromptTemplates.modifyBullet(requirement, bullet)).trim();
            logLlm("LLM modify-bullet", result);
            return result;
        } catch (Exception e) {
            System.err.println("[warn] bullet modification failed: " + e.getMessage());
            return bullet;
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
