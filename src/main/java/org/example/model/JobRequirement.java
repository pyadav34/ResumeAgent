package org.example.model;

// `keyword` is a short (1-4 word) canonical skill/technology/qualification term used for literal
// text matching against resume lines; `description` is the fuller sentence used in LLM prompts.
public record JobRequirement(String description, String keyword, Priority priority) {
    public enum Priority { HIGH, MED, LOW }
}
