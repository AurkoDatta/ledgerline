package ledgerline.api;

import java.util.LinkedHashMap;
import java.util.Map;

import ledgerline.account.Account;
import ledgerline.account.AccountService;
import ledgerline.account.OpenAccountResult;
import ledgerline.transfer.TransferBodies;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("api")
@RequestMapping("/v1/accounts")
class AccountController {

    private final AccountService accounts;

    AccountController(AccountService accounts) {
        this.accounts = accounts;
    }

    @PutMapping("/{accountId}")
    ResponseEntity<Map<String, Object>> open(@PathVariable String accountId,
                                             @RequestBody(required = false) AccountRequestBody body) {
        String id = RequestRules.accountId(accountId, "accountId");
        if (body == null || body.allowOverdraft() == null) {
            throw ApiProblem.badRequest(RequestRules.VALIDATION_FAILED, "currency and allowOverdraft are required");
        }
        String currency = RequestRules.currency(body.currency());
        OpenAccountResult result = accounts.open(id, currency, body.allowOverdraft());
        return switch (result) {
            case OpenAccountResult.Created created -> ResponseEntity.status(201).body(view(created.account()));
            case OpenAccountResult.AlreadyExists existing -> ResponseEntity.ok(view(existing.account()));
            case OpenAccountResult.ExistsDifferent different -> throw ApiProblem.conflict(
                    "ACCOUNT_EXISTS_DIFFERENT", "Account " + id + " already exists with other fields");
        };
    }

    @GetMapping("/{accountId}")
    Map<String, Object> get(@PathVariable String accountId) {
        return accounts.find(accountId)
                .map(AccountController::view)
                .orElseThrow(() -> ApiProblem.notFound("ACCOUNT_NOT_FOUND", "No account " + accountId));
    }

    private static Map<String, Object> view(Account a) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", a.id());
        body.put("currency", a.currency());
        body.put("allowOverdraft", a.allowOverdraft());
        body.put("balance", a.balance());
        body.put("entrySeq", a.entrySeq());
        body.put("createdAt", TransferBodies.timestamp(a.createdAt()));
        return body;
    }
}
