package tcm.replenish;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tcm.core.UserService.User;
import tcm.inventory.StockService;

@RestController
@RequestMapping("/api/v1")
class ReplenishController {

    record Pars(List<ReplenishService.Par> rows) {}
    record Order(long itemId, long productId, int qty, Integer expectedInTransit) {}
    record Task(long itemId, long productId) {}
    record Restock(long itemId, long productId, int qty, Long batchId, String reason) {}

    private final ReplenishService replenish;

    ReplenishController(ReplenishService replenish) {
        this.replenish = replenish;
    }

    @GetMapping("/reorder-suggestions")
    List<ReplenishService.Scope> scopes(@AuthenticationPrincipal User actor) {
        return replenish.scopes(actor.id());
    }

    @PutMapping("/par-policies")
    void savePars(@AuthenticationPrincipal User actor, @RequestBody Pars body) {
        replenish.savePars(actor, body.rows());
    }

    @PostMapping("/reorder-marks")
    @ResponseStatus(HttpStatus.CREATED)
    void mark(@AuthenticationPrincipal User actor, @RequestBody Order body) {
        replenish.mark(actor, body.itemId(), body.productId(), body.qty(), body.expectedInTransit());
    }

    @DeleteMapping("/reorder-marks/{itemId}/{productId}")
    void unmark(@AuthenticationPrincipal User actor, @PathVariable long itemId, @PathVariable long productId) {
        replenish.unmark(actor, itemId, productId);
    }

    @PostMapping("/restock-claims")
    @ResponseStatus(HttpStatus.CREATED)
    void claim(@AuthenticationPrincipal User actor, @RequestBody Task body) {
        replenish.claim(actor, body.itemId(), body.productId());
    }

    @DeleteMapping("/restock-claims/{itemId}/{productId}")
    void release(@AuthenticationPrincipal User actor, @PathVariable long itemId, @PathVariable long productId) {
        replenish.release(actor, itemId, productId);
    }

    @PostMapping("/restock")
    @ResponseStatus(HttpStatus.CREATED)
    StockService.Result restock(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                                @RequestBody Restock body) {
        return replenish.restock(actor, key, body.itemId(), body.productId(), body.qty(), body.batchId(),
                body.reason());
    }
}
