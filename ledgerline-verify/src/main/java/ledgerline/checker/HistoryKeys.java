package ledgerline.checker;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import ledgerline.history.Attempt;
import ledgerline.history.EventType;
import ledgerline.history.History;
import tools.jackson.databind.JsonNode;

/**
 * What the history says about each idempotency key (DESIGN.md 5.1). A key is settled when some
 * attempt got {@code ok} or a 422; every other key is resolved from the database.
 */
final class HistoryKeys {

    static final class KeyInfo {
        final String key;
        final String f;
        final JsonNode request;
        final Set<String> okTransferIds = new HashSet<>();
        boolean ok;
        boolean rejected;

        KeyInfo(String key, String f, JsonNode request) {
            this.key = key;
            this.f = f;
            this.request = request;
        }

        boolean settled() {
            return ok || rejected;
        }

        boolean isMint() {
            return "mint".equals(f);
        }

        long amount() {
            return request != null && request.hasNonNull("amount") ? request.get("amount").asLong() : 0;
        }
    }

    private final Map<String, KeyInfo> keys = new LinkedHashMap<>();

    private HistoryKeys(History history) {
        for (Attempt attempt : history.attempts()) {
            if (!isTransferLike(attempt.f())) {
                continue;
            }
            KeyInfo info = keys.computeIfAbsent(
                    attempt.key(), k -> new KeyInfo(k, attempt.f(), attempt.invoke().value()));
            if (attempt.outcome() == EventType.OK) {
                info.ok = true;
                JsonNode value = attempt.completion().value();
                if (value != null && value.hasNonNull("transferId")) {
                    info.okTransferIds.add(value.get("transferId").asString());
                }
            } else if (attempt.outcome() == EventType.FAIL && Integer.valueOf(422).equals(attempt.completion().http())) {
                info.rejected = true;
            }
        }
    }

    static HistoryKeys of(History history) {
        return new HistoryKeys(history);
    }

    Map<String, KeyInfo> keys() {
        return keys;
    }

    /** Accounts that appear as the debit side of a mint. They are the funding accounts. */
    Set<String> fundingAccounts() {
        Set<String> funding = new HashSet<>();
        for (KeyInfo info : keys.values()) {
            if (info.isMint() && info.request != null && info.request.hasNonNull("debit")) {
                funding.add(info.request.get("debit").asString());
            }
        }
        return funding;
    }

    private static boolean isTransferLike(String f) {
        return "transfer".equals(f) || "mint".equals(f);
    }
}
