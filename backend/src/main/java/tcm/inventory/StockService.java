package tcm.inventory;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tcm.catalog.CatalogService;
import tcm.core.AuditService;
import tcm.core.ParamService;
import tcm.core.UserService.User;

/**
 * 庫存過帳（spec-030）。帳本唯加（IR-1），餘額只由本類別更新且不得為負（IR-2）。
 * 每個作業先鎖住該藥品，因此同一藥品的作業依序執行；結束前檢查使用中、原位各最多 1 罐。
 */
@Service
public class StockService {

    static final ZoneId ZONE = ZoneId.of("Asia/Taipei");
    private static final int MAX_QTY = 999;

    record Init(Long productId, String lotNo, LocalDate expiry, int qtyA, int qtyS, int qtyB, int qtyC) {}
    record Receive(Long productId, String lotNo, LocalDate expiry, String supplier, LocalDate arrivalDate,
                   int qty, String shortReason, boolean confirmFarExpiry, LocalDateTime occurredAt) {}
    record Open(Long itemId, LocalDateTime occurredAt) {}
    record Refill(Long itemId, String from, LocalDateTime occurredAt) {}
    record Empty(Long itemId, LocalDateTime occurredAt) {}
    record Correction(String lotNo, LocalDate expiry, String reason) {}
    record Transfer(Long batchId, String from, String to, int qty, LocalDateTime occurredAt) {}
    record Dispose(Long batchId, String zone, Integer qty, String reason, LocalDateTime occurredAt) {}
    public record Count(long batchId, int counted, boolean needsRecount, boolean differs) {}
    /** 未過期罐數（依廠牌品項）。 */
    public record Quantity(long productId, int s, int b, int c) {}
    public record Receipt(long productId, int qty, Instant recordedAt) {}
    public record Result(long operationId, boolean replayed, Integer unopened, Long movementId) {}

    record Batch(long batchId, long productId, String lot, LocalDate expiry, int a, int s, int b, int c) {
        int in(String zone) {
            return switch (zone) { case "A" -> a; case "S" -> s; case "B" -> b; default -> c; };
        }
    }

    /** 一次作業的共同資訊。 */
    private record Op(long id, long actor, Instant occurred, long itemId, String section) {}

    private static final String BATCHES = """
            SELECT t.id AS batch_id, t.product_id, t.lot_no AS lot, t.expiry_date AS expiry,
                   coalesce(sum(b.qty) FILTER (WHERE l.zone = 'A'), 0)::int AS a,
                   coalesce(sum(b.qty) FILTER (WHERE l.zone = 'S'), 0)::int AS s,
                   coalesce(sum(b.qty) FILTER (WHERE l.zone = 'B'), 0)::int AS b,
                   coalesce(sum(b.qty) FILTER (WHERE l.zone = 'C'), 0)::int AS c
            FROM inventory.batch t
            JOIN inventory.stock_balance b ON b.batch_id = t.id
            JOIN inventory.location l ON l.id = b.location_id
            WHERE b.qty > 0""";

    private final JdbcClient db;
    private final CatalogService catalog;
    private final ParamService params;
    private final AuditService audit;
    private final ObjectMapper json;

    StockService(JdbcClient db, CatalogService catalog, ParamService params, AuditService audit, ObjectMapper json) {
        this.audit = audit;
        this.json = json;
        this.db = db;
        this.catalog = catalog;
        this.params = params;
    }

    static LocalDate today() {
        return LocalDate.now(ZONE);
    }

    List<Batch> allBatches() {
        return db.sql(BATCHES + " GROUP BY t.id ORDER BY t.expiry_date, t.first_received_date, t.lot_no, t.id")
                .query(Batch.class).list();
    }

    // ---- 作業 ----

    @Transactional
    public Result init(User actor, String key, Init in) {
        requireBatchFields(in.productId(), in.lotNo(), in.expiry());
        checkQty(in.qtyA(), in.qtyS(), in.qtyB(), in.qtyC());
        var product = product(in.productId());
        catalog.lockItemForStock(product.itemId());
        Op op = begin("INI", key, actor, null, product.itemId(), in);
        if (op == null) return replay("INI", key, actor, in);
        if (!params.lockedValue("init.mode_open").equals("true")) {
            throw error(CONFLICT, "E-INIT-CLOSED：期初建帳已結束");
        }
        requireActive(in.productId());
        long batch = batchId(actor, in.productId(), in.lotNo(), in.expiry(), null, null);
        String[] zones = {"A", "S", "B", "C"};
        int[] quantities = {in.qtyA(), in.qtyS(), in.qtyB(), in.qtyC()};
        for (int i = 0; i < zones.length; i++) {
            if (quantities[i] > 0) move(op, "INI", batch, null, zones[i], quantities[i], null, null);
        }
        return finish(op);
    }

    @Transactional
    public Result receive(User actor, String key, Receive in) {
        requireBatchFields(in.productId(), in.lotNo(), in.expiry());
        checkQty(in.qty());
        var product = product(in.productId());
        catalog.lockItemForStock(product.itemId());
        LocalDate today = today();
        LocalDate arrival = in.arrivalDate() == null ? today : in.arrivalDate();
        String supplier = text(in.supplier(), 60);
        Op op = begin("RCV", key, actor, in.occurredAt(), product.itemId(), in, supplier, arrival);
        if (op == null) return replay("RCV", key, actor, in);
        requireActive(in.productId());
        if (in.expiry().isBefore(today)) throw error(CONFLICT, "E-BATCH-EXPIRED：已過期，拒收");
        if (arrival.isAfter(today)) throw error(BAD_REQUEST, "到貨日不可填未來");
        String reason = text(in.shortReason(), 200);
        int minDays = Integer.parseInt(params.lockedValue("expiry.min_days_on_receipt"));
        boolean shortDated = ChronoUnit.DAYS.between(today, in.expiry()) < minDays;
        if (shortDated && reason == null) {
            throw error(BAD_REQUEST, "E-REASON-REQUIRED：剩餘效期不足 " + minDays + " 天，請填收貨原因");
        }
        if (in.expiry().isAfter(today.plusYears(10)) && !in.confirmFarExpiry()) {
            throw error(BAD_REQUEST, "效期超過 10 年，請確認是否打錯");
        }
        long batch = batchId(actor, in.productId(), in.lotNo(), in.expiry(), supplier, arrival);
        // 到貨一律入中央儲藏；往上方備用走調撥（依效期取）
        move(op, "RCV", batch, null, "C", in.qty(), shortDated ? reason : null, null);
        return finish(op);
    }

    /** 開新罐只扣原位待用；使用中的舊罐自動記為用罄。 */
    @Transactional
    public Result open(User actor, String key, Open in) {
        long itemId = require(in.itemId(), "請選擇藥品");
        catalog.lockItemForStock(itemId);
        Op op = begin("OPN", key, actor, in.occurredAt(), itemId, in);
        if (op == null) return replay("OPN", key, actor, in);
        List<Batch> batches = batchesOf(itemId);
        Batch standby = batches.stream().filter(x -> x.s() > 0).findFirst().orElseThrow(
                () -> error(CONFLICT, "E-STOCK-NEGATIVE：原位待用沒有罐，請先按「上方備用 → 原位待用」"));
        if (standby.expiry().isBefore(today())) {
            throw error(CONFLICT, "E-BATCH-EXPIRED：原位那罐已過期，請先到效期管理報廢");
        }
        int over = batches.stream().mapToInt(Batch::a).sum() - catalog.limits(itemId).maxInUse() + 1;
        for (Batch used : batches) {
            int take = Math.min(over, used.a());
            if (take > 0) {
                move(op, "EMP", used.batchId(), "A", null, take, null, null);
                over -= take;
            }
        }
        move(op, "OPN", standby.batchId(), "S", "A", 1, null, null);
        return finish(op);
    }

    /** 使用中那罐用完、但原位沒有待用罐可開時，單獨記用罄。 */
    @Transactional
    public Result empty(User actor, String key, Empty in) {
        long itemId = require(in.itemId(), "請選擇藥品");
        catalog.lockItemForStock(itemId);
        Op op = begin("EMP", key, actor, in.occurredAt(), itemId, in);
        if (op == null) return replay("EMP", key, actor, in);
        List<Batch> used = batchesOf(itemId).stream().filter(x -> x.a() > 0).toList();
        if (used.isEmpty()) throw error(CONFLICT, "E-STOCK-NEGATIVE：使用中沒有罐");
        move(op, "EMP", used.get(0).batchId(), "A", null, 1, null, null); // 一次記一罐
        return finish(op);
    }

    /** 更正打錯的批號或效期（僅藥師）。帳本指向批次編號，數量不受影響。 */
    @Transactional
    public void correctBatch(User actor, long batchId, Correction in) {
        BatchRef batch = batchRef(batchId);
        catalog.lockItemForStock(batch.itemId());
        requireBatchFields(batch.productId(), in.lotNo(), in.expiry());
        String reason = text(in.reason(), 200);
        if (reason == null) throw error(BAD_REQUEST, "E-REASON-REQUIRED：請填更正原因");
        String lot = in.lotNo().strip();
        String oldLot = db.sql("SELECT lot_no FROM inventory.batch WHERE id = ?").param(batchId)
                .query(String.class).single();
        if (oldLot.equals(lot) && batch.expiry().equals(in.expiry())) throw error(BAD_REQUEST, "內容沒有改變");
        boolean duplicate = db.sql("""
                        SELECT EXISTS(SELECT 1 FROM inventory.batch
                        WHERE product_id = ? AND lot_no = ? AND expiry_date = ? AND id <> ?)""")
                .params(batch.productId(), lot, in.expiry(), batchId).query(Boolean.class).single();
        if (duplicate) throw error(CONFLICT, "已有相同批號與效期的批次，請改用沖銷後重新登錄");
        db.sql("UPDATE inventory.batch SET lot_no = ?, expiry_date = ? WHERE id = ?")
                .params(lot, in.expiry(), batchId).update();
        audit.record(actor.id(), "CORRECT", "batch", String.valueOf(batchId),
                Map.of("lot", oldLot, "expiry", batch.expiry().toString()),
                Map.of("lot", lot, "expiry", in.expiry().toString()), reason);
    }

    /** 補位：依效期由近到遠取一罐放回原位。from 空白時先找上方備用，再找中央儲藏。 */
    @Transactional
    public Result refill(User actor, String key, Refill in) {
        long itemId = require(in.itemId(), "請選擇藥品");
        if (in.from() != null && !in.from().equals("B")) throw error(BAD_REQUEST, "來源不正確");
        catalog.lockItemForStock(itemId);
        Op op = begin("RPL", key, actor, in.occurredAt(), itemId, in);
        if (op == null) return replay("RPL", key, actor, in);
        List<Batch> batches = batchesOf(itemId);
        int limit = catalog.limits(itemId).maxStandby();
        if (batches.stream().mapToInt(Batch::s).sum() >= limit) {
            throw error(CONFLICT, "E-SPOT-OCCUPIED：原位待用已滿（最多 " + limit + " 罐）");
        }
        LocalDate today = today();
        for (String zone : in.from() == null ? List.of("B", "C") : List.of("B")) {
            var source = batches.stream() // 已依效期排序
                    .filter(x -> x.in(zone) > 0 && !x.expiry().isBefore(today)).findFirst();
            if (source.isPresent()) {
                move(op, "RPL", source.get().batchId(), zone, "S", 1, null, null);
                return finish(op);
            }
        }
        throw error(CONFLICT, "E-STOCK-NEGATIVE：" + (in.from() == null ? "沒有可補的罐，請叫貨" : "上方備用沒有可用的罐"));
    }

    @Transactional
    public Result transfer(User actor, String key, Transfer in) {
        var allowed = List.of("S", "B", "C");
        if (in.from() == null || in.to() == null || !allowed.contains(in.from()) || !allowed.contains(in.to())
                || in.from().equals(in.to())) {
            throw error(BAD_REQUEST, "E-ZONE-INVALID：調撥只能在原位、上方、中央之間，且來源與目的不同");
        }
        checkQty(in.qty());
        BatchRef batch = batchRef(in.batchId());
        catalog.lockItemForStock(batch.itemId());
        Op op = begin("TRF", key, actor, in.occurredAt(), batch.itemId(), in);
        if (op == null) return replay("TRF", key, actor, in);
        if (batch.expiry().isBefore(today()) && !in.to().equals("C")) {
            throw error(CONFLICT, "E-BATCH-EXPIRED：過期批次只能移到中央儲藏");
        }
        move(op, "TRF", in.batchId(), in.from(), in.to(), in.qty(), null, null);
        return finish(op);
    }

    /** 報廢某批次在某區的全部罐數，送出即入帳（IR-6）。 */
    @Transactional
    public Result dispose(User actor, String key, Dispose in) {
        if (in.zone() == null || !List.of("A", "S", "B", "C").contains(in.zone())) {
            throw error(BAD_REQUEST, "E-ZONE-INVALID：儲位不正確");
        }
        String reason = text(in.reason(), 200);
        if (reason == null || reason.equals("其他")) {
            throw error(BAD_REQUEST, "E-REASON-REQUIRED：請填報廢原因");
        }
        BatchRef batch = batchRef(in.batchId());
        catalog.lockItemForStock(batch.itemId());
        Op op = begin("DSP", key, actor, in.occurredAt(), batch.itemId(), in);
        if (op == null) return replay("DSP", key, actor, in);
        int qty = batchesOf(batch.itemId()).stream().filter(x -> x.batchId() == in.batchId())
                .mapToInt(x -> x.in(in.zone())).sum();
        if (qty == 0) throw error(CONFLICT, "E-STOCK-NEGATIVE：這個儲位沒有這批的罐");
        // 只丟使用者確認過的罐數；期間有人調入或取走就要重看
        if (in.qty() == null || in.qty() != qty) throw error(CONFLICT, "數量已變動，目前是 " + qty + " 罐，請重新確認");
        move(op, "DSP", in.batchId(), in.zone(), null, qty, reason, null);
        audit.record(actor.id(), "DISPOSE", "batch", String.valueOf(in.batchId()), null,
                Map.of("zone", in.zone(), "qty", qty), reason);
        return finish(op);
    }

    /** 沖銷整個作業（例如開新罐的用罄與開封一起反向）。 */
    @Transactional
    public Result reverse(User actor, String key, long movementId) {
        record Line(long id, String type, long batchId, String fromZone, String toZone, int qty,
                    long actorId, Timestamp recordedAt, Long opId) {}
        String select = """
                SELECT m.id, m.move_type AS type, m.batch_id, f.zone AS from_zone, t.zone AS to_zone, m.qty,
                       m.actor_id, m.recorded_at, m.ref_id AS op_id
                FROM inventory.stock_movement m
                LEFT JOIN inventory.location f ON f.id = m.from_location_id
                LEFT JOIN inventory.location t ON t.id = m.to_location_id
                """;
        Line target = db.sql(select + "WHERE m.id = ? AND m.ref_type = 'op'").param(movementId)
                .query(Line.class).optional().orElseThrow(() -> error(NOT_FOUND, "找不到異動"));
        BatchRef batch = batchRef(target.batchId());
        catalog.lockItemForStock(batch.itemId());
        Op op = begin("REV", key, actor, null, batch.itemId(), movementId);
        if (op == null) return replay("REV", key, actor, movementId);
        if (target.type().equals("REV")) throw error(CONFLICT, "沖銷本身不能再沖銷");
        boolean ownToday = target.actorId() == actor.id()
                && target.recordedAt().toInstant().atZone(ZONE).toLocalDate().equals(today());
        boolean allowed = actor.roles().contains("PHARMACIST")
                || (ownToday && actor.roles().contains("DISPENSER"))
                || (ownToday && actor.roles().contains("ASSISTANT") && target.type().equals("RCV"));
        if (!allowed) throw error(FORBIDDEN, "只能沖銷自己當日的異動，其他請藥師處理");
        List<Line> lines = db.sql(select + "WHERE m.ref_type = 'op' AND m.ref_id = ? ORDER BY m.id DESC")
                .param(target.opId()).query(Line.class).list();
        boolean done = db.sql("""
                        SELECT EXISTS(SELECT 1 FROM inventory.stock_movement r
                        JOIN inventory.stock_movement m ON m.id = r.reversal_of
                        WHERE m.ref_type = 'op' AND m.ref_id = ?)""")
                .param(target.opId()).query(Boolean.class).single();
        if (done) throw error(CONFLICT, "E-ALREADY-REVERSED：這筆已經沖銷過");
        for (Line line : lines) {
            if (line.fromZone() != null) { // 沖銷後罐會回到庫內
                BatchRef returned = batchRef(line.batchId());
                requireActive(returned.productId()); // 停用的品項不能再有庫存
                boolean toDispensing = line.fromZone().equals("B") || line.fromZone().equals("S");
                if (toDispensing && (line.type().equals("TRF") || line.type().equals("RPL"))
                        && returned.expiry().isBefore(today())) {
                    throw error(CONFLICT, "E-BATCH-EXPIRED：這批已過期，不能沖銷回" + (line.fromZone().equals("B") ? "上方備用" : "原位"));
                }
            }
            move(op, "REV", line.batchId(), line.toZone(), line.fromZone(), line.qty(), "沖銷 #" + line.id(), line.id());
        }
        return finish(op);
    }

    // ---- 上方備用區補貨（spec-040 §3） ----

    /** 由中央取 qty 罐到上方備用。batchId 空白依效期自動取；改選較晚到期的批次要填原因。 */
    @Transactional
    public Result restock(User actor, String key, long itemId, List<Long> products, int target, int qty,
                          Long batchId, String rawReason) {
        checkQty(qty);
        catalog.lockItemForStock(itemId);
        String reason = text(rawReason, 200);
        Object content = Arrays.asList(itemId, products, qty, batchId, reason);
        Op op = begin("RPL", key, actor, null, itemId, content);
        if (op == null) return replay("RPL", key, actor, content);
        LocalDate today = today();
        List<Batch> batches = batchesOf(itemId).stream()
                .filter(x -> products.contains(x.productId()) && !x.expiry().isBefore(today)).toList();
        int spare = batches.stream().mapToInt(Batch::b).sum();
        if (spare + qty > target) {
            throw error(CONFLICT, "上方備用目前 " + spare + " 罐、目標 " + target + " 罐，數量已變動，請重新確認");
        }
        List<Batch> sources = batches.stream().filter(x -> x.c() > 0).toList();
        if (batchId != null) {
            Batch chosen = sources.stream().filter(x -> x.batchId() == batchId).findFirst()
                    .orElseThrow(() -> error(CONFLICT, "這一批中央已沒有可用的罐，請重新選擇"));
            if (chosen.expiry().isAfter(sources.get(0).expiry()) && reason == null) {
                throw error(BAD_REQUEST, "E-REASON-REQUIRED：改拿較晚到期的批次，請填原因");
            }
            sources = List.of(chosen);
        }
        int left = qty;
        for (Batch batch : sources) {
            int take = Math.min(left, batch.c());
            if (take > 0) {
                move(op, "RPL", batch.batchId(), "C", "B", take, batchId == null ? null : reason, null);
                left -= take;
            }
        }
        if (left > 0) throw error(CONFLICT, "E-STOCK-NEGATIVE：中央儲藏不足");
        return finish(op);
    }

    public List<Quantity> unexpiredQuantities() {
        LocalDate today = today();
        return allBatches().stream().filter(x -> !x.expiry().isBefore(today))
                .map(x -> new Quantity(x.productId(), x.s(), x.b(), x.c())).toList();
    }

    /** 之後記帳且未被沖銷的到貨，供「已叫貨」扣抵。 */
    public List<Receipt> receiptsAfter(Instant since) {
        record Row(long productId, int qty, Timestamp recordedAt) {}
        return db.sql("""
                        SELECT t.product_id, m.qty, m.recorded_at FROM inventory.stock_movement m
                        JOIN inventory.batch t ON t.id = m.batch_id
                        WHERE m.move_type = 'RCV' AND m.recorded_at > ?
                          AND NOT EXISTS (SELECT 1 FROM inventory.stock_movement r WHERE r.reversal_of = m.id)""")
                .param(Timestamp.from(since)).query(Row.class).list().stream()
                .map(r -> new Receipt(r.productId(), r.qty(), r.recordedAt().toInstant())).toList();
    }

    // ---- 盤點（spec-030 §8） ----

    /** 輸入實盤數的當下記住帳面數；counted 空白代表取消這一列。 */
    @Transactional
    public boolean saveCount(User actor, long batchId, String zone, Integer counted) {
        checkZone(zone);
        BatchRef batch = batchRef(batchId);
        catalog.lockItemForStock(batch.itemId());
        long location = locationId(zone, section(batch.itemId()));
        if (counted == null) {
            db.sql("DELETE FROM inventory.stocktake_draft WHERE actor_id = ? AND batch_id = ? AND location_id = ?")
                    .params(actor.id(), batchId, location).update();
            return false;
        }
        if (counted < 0 || counted > MAX_QTY) throw error(BAD_REQUEST, "罐數需為 0～" + MAX_QTY);
        int book = db.sql("SELECT coalesce(sum(qty), 0)::int FROM inventory.stock_balance WHERE batch_id = ? AND location_id = ?")
                .params(batchId, location).query(Integer.class).single();
        db.sql("""
                INSERT INTO inventory.stocktake_draft(actor_id, batch_id, location_id, counted_qty, book_qty)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (actor_id, batch_id, location_id)
                DO UPDATE SET counted_qty = excluded.counted_qty, book_qty = excluded.book_qty, input_at = now()""")
                .params(actor.id(), batchId, location, counted, book).update();
        return counted != book;
    }

    /** 這個人在這一區尚未送出的盤點列（超過 24 小時的作廢）。 */
    @Transactional
    public List<Count> counts(User actor, String zone) {
        checkZone(zone);
        db.sql("DELETE FROM inventory.stocktake_draft WHERE actor_id = ? AND input_at < now() - interval '24 hours'")
                .param(actor.id()).update();
        return db.sql("""
                        SELECT d.batch_id, d.counted_qty AS counted, """ + STALE + """
                        AS needs_recount, d.counted_qty <> d.book_qty AS differs
                        FROM inventory.stocktake_draft d JOIN inventory.location l ON l.id = d.location_id
                        WHERE d.actor_id = ? AND l.zone = ? ORDER BY d.batch_id""")
                .params(actor.id(), zone).query(Count.class).list();
    }

    /** 依輸入當下的差額過 ADJ（不覆寫餘額）；任一列有問題就整張不過帳。 */
    @Transactional
    public int postCounts(User actor, String key, String zone, Map<Long, String> rawReasons) {
        checkZone(zone);
        record Line(long batchId, long locationId, int counted, int book, boolean needsRecount) {}
        db.sql("""
                        SELECT d.batch_id FROM inventory.stocktake_draft d
                        JOIN inventory.location l ON l.id = d.location_id
                        WHERE d.actor_id = ? AND l.zone = ?""")
                .params(actor.id(), zone).query(Long.class).list().stream()
                .map(id -> batchRef(id).itemId()).distinct().sorted() // 依藥品編號固定取鎖順序
                .forEach(catalog::lockItemForStock);
        List<Line> lines = db.sql("""
                        SELECT d.batch_id, d.location_id, d.counted_qty AS counted, d.book_qty AS book,
                               """ + STALE + """
                        AS needs_recount
                        FROM inventory.stocktake_draft d JOIN inventory.location l ON l.id = d.location_id
                        WHERE d.actor_id = ? AND l.zone = ? ORDER BY d.batch_id FOR UPDATE OF d""")
                .params(actor.id(), zone).query(Line.class).list();
        if (lines.isEmpty()) throw error(CONFLICT, "沒有要送出的盤點資料");
        if (lines.stream().anyMatch(Line::needsRecount)) {
            throw error(CONFLICT, "清點後帳面已被補登或更正，標示的列請重盤");
        }
        List<Line> differences = lines.stream().filter(x -> x.counted() != x.book()).toList();
        var reasons = new java.util.HashMap<Long, String>(); // 依批次：每個不符的列各自留原因（IR-6）
        for (Line line : differences) {
            String reason = text(rawReasons == null ? null : rawReasons.get(line.batchId()), 200);
            if (reason == null || reason.equals("其他")) {
                throw error(BAD_REQUEST, "E-REASON-REQUIRED：請在數量不符的列填差異原因");
            }
            reasons.put(line.batchId(), reason);
        }

        var byItem = new TreeMap<Long, List<Line>>();
        for (Line line : differences) {
            byItem.computeIfAbsent(batchRef(line.batchId()).itemId(), x -> new ArrayList<>()).add(line);
        }
        byItem.forEach((itemId, itemLines) -> {
            Op op = begin("ADJ", key + ":" + itemId, actor, null, itemId, zone);
            if (op == null) return;
            for (Line line : itemLines) {
                int delta = line.counted() - line.book();
                if (delta > 0) requireActive(batchRef(line.batchId()).productId());
                move(op, "ADJ", line.batchId(), delta < 0 ? zone : null, delta > 0 ? zone : null,
                        Math.abs(delta), reasons.get(line.batchId()), null);
            }
            finish(op);
        });
        db.sql("""
                DELETE FROM inventory.stocktake_draft d USING inventory.location l
                WHERE l.id = d.location_id AND d.actor_id = ? AND l.zone = ?""").params(actor.id(), zone).update();
        return differences.size();
    }

    /** 清點之後才補登、但發生在清點之前的異動，會讓帳面數漏算。 */
    private static final String STALE = """
            EXISTS(SELECT 1 FROM inventory.stock_movement m WHERE m.batch_id = d.batch_id
                   AND d.location_id IN (m.from_location_id, m.to_location_id)
                   AND m.recorded_at > d.input_at
                   AND (m.occurred_at < d.input_at OR m.move_type IN ('ADJ', 'REV')))""";

    private static void checkZone(String zone) {
        if (zone == null || !List.of("A", "S", "B", "C").contains(zone)) {
            throw error(BAD_REQUEST, "E-ZONE-INVALID：儲位不正確");
        }
    }

    // ---- 內部 ----

    private record Product(long itemId, String section) {}

    private record BatchRef(long productId, long itemId, LocalDate expiry) {}

    private Product product(long productId) {
        var p = catalog.products().stream().filter(x -> x.id() == productId).findFirst()
                .orElseThrow(() -> error(NOT_FOUND, "找不到品項"));
        return new Product(p.itemId(), section(p.itemId()));
    }

    private String section(long itemId) {
        return catalog.items().stream().filter(i -> i.id() == itemId).findFirst()
                .orElseThrow(() -> error(NOT_FOUND, "找不到藥品"))
                .type().equals("EXTRACT_FORMULA") ? "FORMULA" : "SINGLE";
    }

    private BatchRef batchRef(Long batchId) {
        record Row(long productId, LocalDate expiry) {}
        Row row = db.sql("SELECT product_id, expiry_date AS expiry FROM inventory.batch WHERE id = ?")
                .param(require(batchId, "請選擇批次")).query(Row.class).optional()
                .orElseThrow(() -> error(NOT_FOUND, "找不到批次"));
        return new BatchRef(row.productId(), product(row.productId()).itemId(), row.expiry());
    }

    private List<Long> productIds(long itemId) {
        return catalog.products().stream().filter(p -> p.itemId() == itemId).map(p -> p.id()).toList();
    }

    /** 該藥品所有廠牌的在庫批次，依效期、到貨日、批號排序（FEFO）。 */
    private List<Batch> batchesOf(long itemId) {
        List<Long> products = productIds(itemId);
        if (products.isEmpty()) return List.of();
        return db.sql(BATCHES + " AND t.product_id IN (:ids)"
                        + " GROUP BY t.id ORDER BY t.expiry_date, t.first_received_date, t.lot_no, t.id")
                .param("ids", products).query(Batch.class).list();
    }

    private Op begin(String type, String key, User actor, LocalDateTime backdated, long itemId, Object content) {
        return begin(type, key, actor, backdated, itemId, content, null, null);
    }

    /** 建立作業紀錄；同一人以同一請求鍵重送時回傳 null。 */
    private Op begin(String type, String key, User actor, LocalDateTime backdated, long itemId, Object content,
                     String supplier, LocalDate arrival) {
        if (key == null || key.isBlank() || key.length() > 100) throw error(BAD_REQUEST, "缺少 Idempotency-Key");
        Instant now = Instant.now();
        Instant occurred = backdated == null ? now : backdated.atZone(ZONE).toInstant();
        var id = db.sql("""
                        INSERT INTO inventory.operation(op_type, idempotency_key, actor_id, backdated, request_hash,
                                                        supplier, arrival_date)
                        VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING id""")
                .params(Arrays.asList(type, key, actor.id(), backdated != null, hash(content), supplier, arrival))
                .query(Long.class).optional();
        if (id.isEmpty()) return null;
        if (backdated != null) {
            int hours = Integer.parseInt(params.lockedValue("movement.backdate_hours"));
            if (occurred.isAfter(now)) throw error(BAD_REQUEST, "補登時間不可填未來");
            if (occurred.isBefore(now.minus(Duration.ofHours(hours)))) {
                throw error(BAD_REQUEST, "超過可補登的 " + hours + " 小時");
            }
        }
        return new Op(id.get(), actor.id(), occurred, itemId, section(itemId));
    }

    private Result replay(String type, String key, User actor, Object content) {
        record Row(long id, String opType, String requestHash, Integer unopened, Long movementId) {}
        Row row = db.sql("""
                        SELECT o.id, o.op_type, o.request_hash, o.unopened,
                               (SELECT max(m.id) FROM inventory.stock_movement m
                                WHERE m.ref_type = 'op' AND m.ref_id = o.id) AS movement_id
                        FROM inventory.operation o WHERE o.actor_id = ? AND o.idempotency_key = ?""")
                .params(actor.id(), key).query(Row.class).single();
        if (!row.opType().equals(type) || !hash(content).equals(row.requestHash())) {
            throw error(CONFLICT, "這個請求鍵已用在不同內容的作業，請重新送出");
        }
        return new Result(row.id(), true, row.unopened(), row.movementId());
    }

    private String hash(Object content) {
        try {
            byte[] bytes = json.writeValueAsBytes(content);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void move(Op op, String type, long batchId, String from, String to, int qty, String reason,
                      Long reversalOf) {
        Long fromId = from == null ? null : locationId(from, op.section());
        Long toId = to == null ? null : locationId(to, op.section());
        if (fromId != null) {
            int changed = db.sql("""
                            UPDATE inventory.stock_balance SET qty = qty - ?
                            WHERE batch_id = ? AND location_id = ? AND qty >= ?""")
                    .params(qty, batchId, fromId, qty).update();
            if (changed == 0) {
                throw error(CONFLICT, type.equals("REV")
                        ? "E-STOCK-NEGATIVE：無法沖銷，請先沖銷後續異動" : "E-STOCK-NEGATIVE：庫存不足");
            }
        }
        if (toId != null) {
            db.sql("""
                    INSERT INTO inventory.stock_balance AS b(batch_id, location_id, qty, created_by)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT (batch_id, location_id) DO UPDATE SET qty = b.qty + excluded.qty""")
                    .params(batchId, toId, qty, op.actor()).update();
            if (to.equals("A") || to.equals("S")) requireRoom(op.itemId(), to);
        }
        db.sql("""
                INSERT INTO inventory.stock_movement(move_type, batch_id, from_location_id, to_location_id, qty,
                        reason, actor_id, occurred_at, ref_type, ref_id, reversal_of)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'op', ?, ?)""")
                .params(Arrays.asList(type, batchId, fromId, toId, qty, reason, op.actor(),
                        Timestamp.from(op.occurred()), op.id(), reversalOf))
                .update();
    }

    private void requireRoom(long itemId, String zone) {
        var limits = catalog.limits(itemId);
        int limit = zone.equals("A") ? limits.maxInUse() : limits.maxStandby();
        if (batchesOf(itemId).stream().mapToInt(x -> x.in(zone)).sum() > limit) {
            throw error(CONFLICT, "E-SPOT-OCCUPIED：" + (zone.equals("A") ? "使用中" : "原位待用") + "最多 " + limit + " 罐");
        }
    }

    private Result finish(Op op) {
        List<Batch> batches = batchesOf(op.itemId());
        LocalDate today = today();
        int unopened = batches.stream().filter(x -> !x.expiry().isBefore(today))
                .mapToInt(x -> x.s() + x.b() + x.c()).sum();
        Long movement = db.sql("SELECT max(id) FROM inventory.stock_movement WHERE ref_type = 'op' AND ref_id = ?")
                .param(op.id()).query(Long.class).single(); // 畫面的「按錯了，沖銷」用
        db.sql("UPDATE inventory.operation SET unopened = ? WHERE id = ?").params(unopened, op.id()).update();
        return new Result(op.id(), false, unopened, movement);
    }

    private long locationId(String zone, String section) {
        return db.sql("SELECT id FROM inventory.location WHERE zone = ? AND section = ?")
                .params(zone, section).query(Long.class).single();
    }

    private void requireActive(long productId) {
        if (!catalog.lockProductForStock(productId)) throw error(CONFLICT, "品項已停用");
    }

    private long batchId(User actor, long productId, String lot, LocalDate expiry, String supplier, LocalDate arrival) {
        String lotNo = lot.strip();
        db.sql("""
                INSERT INTO inventory.batch(product_id, lot_no, expiry_date, supplier, first_received_date, created_by)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (product_id, lot_no, expiry_date) DO NOTHING""")
                .params(Arrays.asList(productId, lotNo, expiry, supplier, arrival, actor.id())).update();
        return db.sql("SELECT id FROM inventory.batch WHERE product_id = ? AND lot_no = ? AND expiry_date = ?")
                .params(productId, lotNo, expiry).query(Long.class).single();
    }

    private static void requireBatchFields(Long productId, String lot, LocalDate expiry) {
        require(productId, "請選擇廠牌品項");
        if (lot == null || lot.isBlank() || expiry == null) {
            throw error(BAD_REQUEST, "E-EXPIRY-REQUIRED：批號與有效期限必填");
        }
        if (lot.strip().length() > 30 || lot.indexOf('\0') >= 0) throw error(BAD_REQUEST, "批號最多 30 字");
        if (expiry.getYear() < 2000 || expiry.getYear() > 2200) throw error(BAD_REQUEST, "有效期限年份不正確");
    }

    private static void checkQty(int... quantities) {
        if (Arrays.stream(quantities).anyMatch(q -> q < 0 || q > MAX_QTY) || Arrays.stream(quantities).sum() == 0) {
            throw error(BAD_REQUEST, "罐數需為 0～" + MAX_QTY + " 且至少 1 罐");
        }
    }

    private static <T> T require(T value, String message) {
        if (value == null) throw error(BAD_REQUEST, message);
        return value;
    }

    private static String text(String value, int max) {
        if (value == null || value.isBlank()) return null;
        String v = value.strip();
        if (v.length() > max || v.indexOf('\0') >= 0) throw error(BAD_REQUEST, "文字最多 " + max + " 字");
        return v;
    }

    private static ResponseStatusException error(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
