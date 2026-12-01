package ledgerline.checker;

/** One thing that went wrong: the sub-check that found it, and what it is about (a key, an id). */
public record Violation(String subCheck, String subject) {}
