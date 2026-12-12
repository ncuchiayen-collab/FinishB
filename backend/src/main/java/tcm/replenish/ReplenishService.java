package tcm.replenish;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tcm.catalog.CatalogService;
import tcm.core.AuditService;
import tcm.core.UserService;
import tcm.core.UserService.User;
import tcm.inventory.StockService;

/**
 * 備藥與叫貨（spec-040）。只給建議，不自動下單、不自動改目標量（IR-7）。
 * 一個藥品的啟用品項全部經藥師確認可替代時合併計算，否則各廠牌分開（IR-5）。
 */
@Service
class ReplenishService {

    /** productId 為 0 表示整個藥品合併計算。 */
    record Scope(long itemId, long productId, String name, String processing, String type, String maker,
                 List<Long> products, int target, int reorderPoint, int orderUpTo,
                 int standby, int spare, int central, int inTransit, int suggested,
                 String claimedBy, boolean claimedByMe) {}
    record Par(Long itemId, Long productId, Integer target, Integer reorderPoint, Integer orderUpTo) {}

    private record Key(long itemId, long productId) {}
    private record Values(int target, int reorderPoint, int orderUpTo) {}
    private record Mark(int qty, Instant at) {}
    private record Claim(long userId, String name) {}

    private final JdbcClient db;
    private final CatalogService catalog;
    private final StockService stock;
    private final AuditService audit;
    private final UserService users;

    ReplenishService(JdbcClient db, CatalogService catalog, StockService stock, AuditService audit,
                     UserService users) {
        this.db = db;
        this.catalog = catalog;
        this.stock = stock;
        this.audit = audit;
        this.users = users;
    }

    List<Scope> scopes(long viewer) {
        var products = catalog.products().stream().filter(CatalogService.Product::active)
                .collect(Collectors.groupingBy(CatalogService.Product::itemId));
        var quantities = stock.unexpiredQuantities().stream()
                .collect(Collectors.groupingBy(StockService.Quantity::productId));
        Map<Key, Values> pars = pars();
        Map<Key, Mark> marks = marks();
        Map<Key, Claim> claims = claims();
        var receipts = marks.isEmpty() ? List.<StockService.Receipt>of()
                : stock.receiptsAfter(marks.values().stream().map(Mark::at).min(Instant::compareTo).orElseThrow());

        var result = new ArrayList<Scope>();
        for (var item : catalog.items()) { // 已是單方在前、注音順序
            if (!item.active()) continue;
            var own = products.getOrDefault(item.id(), List.of());
            boolean pooled = own.stream().allMatch(p -> p.mappingStatus().equals("CONFIRMED") && p.substitutable());
            var groups = new ArrayList<Map.Entry<Long, List<CatalogService.Product>>>();
            if (pooled) groups.add(Map.entry(0L, own));
            else own.forEach(p -> groups.add(Map.entry(p.id(), List.of(p))));
            for (var group : groups) {
                var ids = group.getValue().stream().map(CatalogService.Product::id).toList();
                Key key = new Key(item.id(), group.getKey());
                Values par = pars.getOrDefault(key, new Values(0, 0, 0));
                var held = ids.stream().flatMap(id -> quantities.getOrDefault(id, List.of()).stream()).toList();
                int s = held.stream().mapToInt(StockService.Quantity::s).sum();
                int b = held.stream().mapToInt(StockService.Quantity::b).sum();
                int c = held.stream().mapToInt(StockService.Quantity::c).sum();
                Mark mark = marks.get(key);
                int transit = mark == null ? 0 : Math.max(0, mark.qty() - receipts.stream()
                        .filter(r -> ids.contains(r.productId()) && r.recordedAt().isAfter(mark.at()))
                        .mapToInt(StockService.Receipt::qty).sum());
                int total = s + b + c;
                int suggested = par.reorderPoint() > 0 && total + transit <= par.reorderPoint()
                        ? Math.max(0, par.orderUpTo() - total - transit) : 0;
                Claim claim = claims.get(key);
                if (claim != null && !(par.target() > b && c > 0)) { // 缺口消失，任務自動取消
                    delete(key);
                    claim = null;
                }
                result.add(new Scope(item.id(), group.getKey(), item.name(), item.processing(), item.type(),
                        group.getKey() == 0 ? null : group.getValue().get(0).manufacturer(), ids,
                        par.target(), par.reorderPoint(), par.orderUpTo(), s, b, c, transit, suggested,
                        claim == null ? null : claim.name(), claim != null && claim.userId() == viewer));
            }
        }
        return result;
    }

    @Transactional
    public void savePars(User actor, List<Par> rows) {
        if (rows == null || rows.size() > 2000) throw error(BAD_REQUEST, "資料不正確");
        Map<Key, Values> before = pars();
        var scopes = scopes(actor.id()).stream().map(x -> new Key(x.itemId(), x.productId())).collect(Collectors.toSet());
        for (Par row : rows) {
            if (row.itemId() == null || row.productId() == null || !valid(row.target())
                    || !valid(row.reorderPoint()) || !valid(row.orderUpTo())) {
                throw error(BAD_REQUEST, "目標量需為 0～999 的整數");
            }
            Key key = new Key(row.itemId(), row.productId());
            if (!scopes.contains(key)) throw error(CONFLICT, "廠牌確認狀態已變動，請重新整理");
            if (row.reorderPoint() > 0 && row.orderUpTo() <= row.reorderPoint()) {
                throw error(BAD_REQUEST, "「叫到幾罐」要大於叫貨點");
            }
            var values = new Values(row.target(), row.reorderPoint(), row.orderUpTo());
            if (values.equals(before.getOrDefault(key, new Values(0, 0, 0)))) continue;
            db.sql("""
                    INSERT INTO replenish.par_policy(item_id, product_id, target_spare, reorder_point, order_up_to, updated_by)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (item_id, product_id) DO UPDATE SET target_spare = excluded.target_spare,
                        reorder_point = excluded.reorder_point, order_up_to = excluded.order_up_to,
                        updated_by = excluded.updated_by, updated_at = now()""")
                    .params(key.itemId(), key.productId(), values.target(), values.reorderPoint(),
                            values.orderUpTo(), actor.id()).update();
            audit.record(actor.id(), "UPDATE", "par_policy", key.itemId() + ":" + key.productId(),
                    before.get(key), values);
        }
    }

    /** 標記已叫貨：只避免重複提醒，不增加庫存。到貨入庫後自動扣抵。 */
    @Transactional
    public void mark(User actor, long itemId, long productId, int qty) {
        if (qty < 1 || qty > 999) throw error(BAD_REQUEST, "罐數需為 1～999");
        catalog.lockItemForStock(itemId);
        Scope scope = scope(actor.id(), itemId, productId);
        db.sql("""
                INSERT INTO replenish.reorder_mark(item_id, product_id, qty, marked_by) VALUES (?, ?, ?, ?)
                ON CONFLICT (item_id, product_id) DO UPDATE
                SET qty = excluded.qty, marked_at = now(), marked_by = excluded.marked_by""")
                .params(itemId, productId, scope.inTransit() + qty, actor.id()).update();
        audit.record(actor.id(), "ORDER_MARK", "reorder_mark", itemId + ":" + productId, null, Map.of("qty", qty));
    }

    @Transactional
    public void unmark(User actor, long itemId, long productId) {
        int removed = db.sql("DELETE FROM replenish.reorder_mark WHERE item_id = ? AND product_id = ?")
                .params(Arrays.asList(itemId, productId)).update();
        if (removed > 0) {
            audit.record(actor.id(), "ORDER_UNMARK", "reorder_mark", itemId + ":" + productId, null, null);
        }
    }

    // ---- 上方備用補貨任務 ----

    /** 開始處理：鎖住這一項，別人不能同時補。 */
    @Transactional
    public void claim(User actor, long itemId, long productId) {
        catalog.lockItemForStock(itemId);
        Scope scope = scope(actor.id(), itemId, productId);
        requireFree(scope);
        if (scope.target() <= scope.spare() || scope.central() == 0) throw error(CONFLICT, "這一項目前不需要補貨");
        db.sql("""
                INSERT INTO replenish.restock_claim(item_id, product_id, claimed_by) VALUES (?, ?, ?)
                ON CONFLICT (item_id, product_id) DO UPDATE SET claimed_by = excluded.claimed_by, claimed_at = now()""")
                .params(itemId, productId, actor.id()).update();
    }

    @Transactional
    public void release(User actor, long itemId, long productId) {
        db.sql("DELETE FROM replenish.restock_claim WHERE item_id = ? AND product_id = ? AND claimed_by = ?")
                .params(itemId, productId, actor.id()).update();
    }

    @Transactional
    public StockService.Result restock(User actor, String key, long itemId, long productId, int qty,
                                       Long batchId, String reason) {
        catalog.lockItemForStock(itemId);
        Scope scope = scope(actor.id(), itemId, productId);
        requireFree(scope);
        if (scope.target() == 0) throw error(CONFLICT, "這個藥品沒有上方目標量");
        var result = stock.restock(actor, key, itemId, scope.products(), scope.target(), qty, batchId, reason);
        delete(new Key(itemId, productId));
        return result;
    }

    private static void requireFree(Scope scope) {
        if (scope.claimedBy() != null && !scope.claimedByMe()) {
            throw error(CONFLICT, "E-TASK-TAKEN：" + scope.claimedBy() + "正在補這一項");
        }
    }

    private void delete(Key key) {
        db.sql("DELETE FROM replenish.restock_claim WHERE item_id = ? AND product_id = ?")
                .params(key.itemId(), key.productId()).update();
    }

    private Map<Key, Claim> claims() {
        record Row(long itemId, long productId, long claimedBy) {}
        Map<Long, String> names = users.displayNames();
        return db.sql("""
                        SELECT item_id, product_id, claimed_by FROM replenish.restock_claim
                        WHERE claimed_at > now() - interval '2 hours'""")
                .query(Row.class).list().stream().collect(Collectors.toMap(
                        r -> new Key(r.itemId(), r.productId()),
                        r -> new Claim(r.claimedBy(), names.get(r.claimedBy()))));
    }

    private Scope scope(long viewer, long itemId, long productId) {
        return scopes(viewer).stream().filter(x -> x.itemId() == itemId && x.productId() == productId).findFirst()
                .orElseThrow(() -> error(CONFLICT, "廠牌確認狀態已變動，請重新整理"));
    }

    private Map<Key, Values> pars() {
        record Row(long itemId, long productId, int target, int reorderPoint, int orderUpTo) {}
        return db.sql("""
                        SELECT item_id, product_id, target_spare AS target, reorder_point, order_up_to
                        FROM replenish.par_policy""")
                .query(Row.class).list().stream().collect(Collectors.toMap(
                        r -> new Key(r.itemId(), r.productId()),
                        r -> new Values(r.target(), r.reorderPoint(), r.orderUpTo())));
    }

    private Map<Key, Mark> marks() {
        record Row(long itemId, long productId, int qty, Timestamp markedAt) {}
        return db.sql("SELECT item_id, product_id, qty, marked_at FROM replenish.reorder_mark")
                .query(Row.class).list().stream().collect(Collectors.toMap(
                        r -> new Key(r.itemId(), r.productId()),
                        r -> new Mark(r.qty(), r.markedAt().toInstant())));
    }

    private static boolean valid(Integer value) {
        return value != null && value >= 0 && value <= 999;
    }

    private static ResponseStatusException error(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
