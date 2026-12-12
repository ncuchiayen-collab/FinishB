package tcm.inventory;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tcm.catalog.CatalogService;
import tcm.core.UserService;
import tcm.core.UserService.User;

@RestController
@RequestMapping("/api/v1")
class StockController {

    record BatchView(long batchId, long productId, String manufacturer, String tradeName, String lot,
                     LocalDate expiry, int a, int s, int b, int c) {}
    record ProductView(long id, String manufacturer, String tradeName, String pack, boolean confirmed,
                       boolean substitutable) {}
    record ItemView(long id, String name, String processing, String type, String zhuyin, boolean active,
                    int maxInUse, int maxStandby, List<ProductView> products, List<BatchView> batches) {}
    record Stock(LocalDate today, List<ItemView> items) {}
    record Movement(long id, String type, String itemName, String processing, String manufacturer, String lot,
                    LocalDate expiry, int qty, String from, String to, String reason, String actor,
                    String occurredAt, boolean backdated, boolean reversed, String supplier, LocalDate arrivalDate) {}

    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final StockService stock;
    private final CatalogService catalog;
    private final UserService users;
    private final JdbcClient db;

    StockController(StockService stock, CatalogService catalog, UserService users, JdbcClient db) {
        this.stock = stock;
        this.catalog = catalog;
        this.users = users;
        this.db = db;
    }

    /** 全部藥品（注音順序）與在庫批次。 */
    @GetMapping("/stock")
    Stock stock() {
        var all = catalog.products(); // 只讀一次，避免兩次之間新增品項
        var products = all.stream().collect(Collectors.groupingBy(CatalogService.Product::itemId));
        var byProduct = all.stream()
                .collect(Collectors.toMap(CatalogService.Product::id, Function.identity()));
        var batches = stock.allBatches().stream()
                .collect(Collectors.groupingBy(b -> byProduct.get(b.productId()).itemId()));
        return new Stock(StockService.today(), catalog.items().stream().map(i -> new ItemView(
                i.id(), i.name(), i.processing(), i.type(), i.zhuyin(), i.active(), i.maxInUse(), i.maxStandby(),
                products.getOrDefault(i.id(), List.of()).stream().filter(CatalogService.Product::active)
                        .map(p -> new ProductView(p.id(), p.manufacturer(), p.tradeName(),
                                p.packSize().stripTrailingZeros().toPlainString() + " " + p.packUnit(),
                                p.mappingStatus().equals("CONFIRMED"), p.substitutable())).toList(),
                batches.getOrDefault(i.id(), List.of()).stream().map(b -> {
                    var p = byProduct.get(b.productId());
                    return new BatchView(b.batchId(), b.productId(), p.manufacturer(), p.tradeName(), b.lot(),
                            b.expiry(), b.a(), b.s(), b.b(), b.c());
                }).toList())).toList());
    }

    record Counted(Long batchId, String zone, Integer counted) {}
    record PostCounts(String zone, Map<Long, String> reasons) {}

    @GetMapping("/stocktakes")
    List<StockService.Count> counts(@AuthenticationPrincipal User actor, @RequestParam String zone) {
        return stock.counts(actor, zone);
    }

    @PutMapping("/stocktakes")
    Map<String, Boolean> saveCount(@AuthenticationPrincipal User actor, @RequestBody Counted body) {
        // 只回報符不符合，不回帳面數（盲盤）
        return Map.of("differs", stock.saveCount(actor, body.batchId(), body.zone(), body.counted()));
    }

    @PostMapping("/stocktakes/post")
    Map<String, Integer> postCounts(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                                    @RequestBody PostCounts body) {
        return Map.of("adjusted", stock.postCounts(actor, key, body.zone(), body.reasons()));
    }

    /** 最近的異動；匯出時可要求更多筆。 */
    @GetMapping("/movements")
    List<Movement> movements(@RequestParam(defaultValue = "200") int limit) {
        record Row(long id, String type, long productId, String lot, LocalDate expiry, int qty, String fromZone,
                   String toZone, String reason, long actorId, Timestamp occurredAt, boolean backdated,
                   boolean reversed, String supplier, LocalDate arrivalDate) {}
        var products = catalog.products().stream()
                .collect(Collectors.toMap(CatalogService.Product::id, Function.identity()));
        Map<Long, String> names = users.displayNames();
        return db.sql("""
                        SELECT m.id, m.move_type AS type, t.product_id, t.lot_no AS lot, t.expiry_date AS expiry,
                               m.qty, f.zone AS from_zone, d.zone AS to_zone, m.reason, m.actor_id, m.occurred_at,
                               coalesce(o.backdated, false) AS backdated, o.supplier, o.arrival_date,
                               EXISTS(SELECT 1 FROM inventory.stock_movement r WHERE r.reversal_of = m.id) AS reversed
                        FROM inventory.stock_movement m
                        JOIN inventory.batch t ON t.id = m.batch_id
                        LEFT JOIN inventory.location f ON f.id = m.from_location_id
                        LEFT JOIN inventory.location d ON d.id = m.to_location_id
                        LEFT JOIN inventory.operation o ON m.ref_type = 'op' AND o.id = m.ref_id
                        ORDER BY m.id DESC LIMIT ?""")
                .param(Math.max(1, Math.min(limit, 100_000))).query(Row.class).list().stream().map(r -> {
                    var p = products.get(r.productId());
                    return new Movement(r.id(), r.type(), p.itemName(), p.processing(), p.manufacturer(), r.lot(),
                            r.expiry(), r.qty(), r.fromZone(), r.toZone(), r.reason(), names.get(r.actorId()),
                            r.occurredAt().toInstant().atZone(StockService.ZONE).format(MINUTE),
                            r.backdated(), r.reversed(), r.supplier(), r.arrivalDate());
                }).toList();
    }

    @PostMapping("/movements/init")
    @ResponseStatus(HttpStatus.CREATED)
    StockService.Result init(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                             @RequestBody StockService.Init body) {
        return stock.init(actor, key, body);
    }

    @PostMapping("/movements/receive")
    @ResponseStatus(HttpStatus.CREATED)
    StockService.Result receive(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                                @RequestBody StockService.Receive body) {
        return stock.receive(actor, key, body);
    }

    @PostMapping("/movements/open")
    @ResponseStatus(HttpStatus.CREATED)
    StockService.Result open(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                             @RequestBody StockService.Open body) {
        return stock.open(actor, key, body);
    }

    @PostMapping("/movements/empty")
    @ResponseStatus(HttpStatus.CREATED)
    StockService.Result empty(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                              @RequestBody StockService.Empty body) {
        return stock.empty(actor, key, body);
    }

    @PostMapping("/batches/{id}/correct")
    void correct(@AuthenticationPrincipal User actor, @PathVariable long id,
                 @RequestBody StockService.Correction body) {
        stock.correctBatch(actor, id, body);
    }

    @PostMapping("/movements/refill")
    @ResponseStatus(HttpStatus.CREATED)
    StockService.Result refill(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                               @RequestBody StockService.Refill body) {
        return stock.refill(actor, key, body);
    }

    @PostMapping("/movements/transfer")
    @ResponseStatus(HttpStatus.CREATED)
    StockService.Result transfer(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                                 @RequestBody StockService.Transfer body) {
        return stock.transfer(actor, key, body);
    }

    @PostMapping("/disposals")
    @ResponseStatus(HttpStatus.CREATED)
    StockService.Result dispose(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                                @RequestBody StockService.Dispose body) {
        return stock.dispose(actor, key, body);
    }

    @PostMapping("/movements/{id}/reverse")
    @ResponseStatus(HttpStatus.CREATED)
    StockService.Result reverse(@AuthenticationPrincipal User actor, @RequestHeader("Idempotency-Key") String key,
                                @PathVariable long id) {
        return stock.reverse(actor, key, id);
    }
}
