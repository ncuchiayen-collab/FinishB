package tcm;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** spec-030 與 test-plan T-E2：庫存作業與反例。 */
class StockTest extends AbstractIT {

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Taipei"));
    private static final LocalDate FAR = TODAY.plusYears(2);

    @Autowired ObjectMapper json;

    private record Drug(long item, long product) {}

    private String unique(String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }

    private JsonNode request(HttpMethod method, String path, String token, String key, Object body, int expected) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        if (key != null) headers.set("Idempotency-Key", key);
        var res = http.exchange(path, method, new HttpEntity<>(body, headers), String.class);
        assertThat(res.getStatusCode().value()).as(path + " " + res.getBody()).isEqualTo(expected);
        try {
            return res.getBody() == null ? null : json.readTree(res.getBody());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode post(String path, String token, Object body, int expected) {
        return request(HttpMethod.POST, "/api/v1" + path, token, UUID.randomUUID().toString(), body, expected);
    }

    private void fails(String path, String token, Object body, int status, String code) {
        assertThat(post(path, token, body, status).get("message").asText()).contains(code);
    }

    private Drug drug() {
        String token = tokenOf("DISPENSER");
        long item = post("/items", token, Map.of("name", unique("藥"), "type", "EXTRACT_SINGLE", "zhuyin", "ㄅ"), 201)
                .get("id").asLong();
        long maker = post("/manufacturers", token, Map.of("name", unique("藥廠")), 201).get("id").asLong();
        long product = post("/products", token, Map.of("itemId", item, "manufacturerId", maker,
                "tradeName", "濃縮散", "packSize", 200, "packUnit", "g"), 201).get("id").asLong();
        return new Drug(item, product);
    }

    private Map<String, Object> batch(long product, LocalDate expiry, int a, int s, int b, int c) {
        return new HashMap<>(Map.of("productId", product, "lotNo", "L1", "expiry", expiry.toString(),
                "qtyA", a, "qtyS", s, "qtyB", b, "qtyC", c));
    }

    private Drug stocked(int a, int s, int b, int c) {
        Drug d = drug();
        post("/movements/init", tokenOf("DISPENSER"), batch(d.product(), FAR, a, s, b, c), 201);
        return d;
    }

    /** 回傳 A,S,B,C，並核對餘額＝帳本累計。 */
    private List<Integer> zones(Drug d) {
        record Sum(String zone, int balance, int ledger) {}
        var rows = db.sql("""
                        SELECT l.zone,
                          coalesce((SELECT sum(qty) FROM inventory.stock_balance b JOIN inventory.batch t ON t.id = b.batch_id
                                    WHERE t.product_id = :p AND b.location_id = l.id), 0)::int AS balance,
                          coalesce((SELECT sum(CASE WHEN m.to_location_id = l.id THEN m.qty ELSE -m.qty END)
                                    FROM inventory.stock_movement m JOIN inventory.batch t ON t.id = m.batch_id
                                    WHERE t.product_id = :p AND l.id IN (m.to_location_id, m.from_location_id)), 0)::int AS ledger
                        FROM inventory.location l WHERE l.section = 'SINGLE' ORDER BY l.id""")
                .param("p", d.product()).query(Sum.class).list();
        rows.forEach(r -> assertThat(r.balance()).as("餘額＝帳本 " + r.zone()).isEqualTo(r.ledger()));
        return rows.stream().map(Sum::balance).toList();
    }

    private long lastMovement(Drug d) {
        return db.sql("""
                        SELECT max(m.id) FROM inventory.stock_movement m JOIN inventory.batch t ON t.id = m.batch_id
                        WHERE t.product_id = ?""").param(d.product()).query(Long.class).single();
    }

    @Test
    void openRefillAndReverseKeepLedgerAndBalanceInStep() {
        String token = tokenOf("DISPENSER");
        Drug d = stocked(1, 1, 3, 0);
        var opened = post("/movements/open", token, Map.of("itemId", d.item()), 201);
        assertThat(opened.get("unopened").asInt()).isEqualTo(3);
        assertThat(zones(d)).containsExactly(1, 0, 3, 0);
        long openMove = lastMovement(d);
        // 原位無罐：拒絕且不動 B、C（T-E2-4）
        fails("/movements/open", token, Map.of("itemId", d.item()), 409, "E-STOCK-NEGATIVE");
        post("/movements/refill", token, Map.of("itemId", d.item()), 201);
        assertThat(zones(d)).containsExactly(1, 1, 2, 0);
        fails("/movements/refill", token, Map.of("itemId", d.item()), 409, "E-SPOT-OCCUPIED");
        // 未先沖補位就沖開新罐（T-E2-3）
        fails("/movements/" + openMove + "/reverse", token, null, 409, "E-SPOT-OCCUPIED");
        post("/movements/" + lastMovement(d) + "/reverse", token, null, 201);
        post("/movements/" + openMove + "/reverse", token, null, 201);
        assertThat(zones(d)).containsExactly(1, 1, 3, 0);
        fails("/movements/" + openMove + "/reverse", token, null, 409, "E-ALREADY-REVERSED");
    }

    @Test
    void sameKeyPostsOnceAndConcurrentOpenSucceedsOnce() {
        String token = tokenOf("DISPENSER");
        Drug d = stocked(0, 1, 2, 0);
        String key = UUID.randomUUID().toString();
        var body = Map.of("itemId", d.item());
        request(HttpMethod.POST, "/api/v1/movements/open", token, key, body, 201);
        var again = request(HttpMethod.POST, "/api/v1/movements/open", token, key, body, 201);
        assertThat(again.get("replayed").asBoolean()).isTrue();
        assertThat(zones(d)).containsExactly(1, 0, 2, 0);

        Drug two = stocked(0, 1, 0, 0);
        var calls = List.of(1, 2).stream().map(n -> CompletableFuture.supplyAsync(() -> {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(token);
            headers.set("Idempotency-Key", UUID.randomUUID().toString());
            return http.exchange("/api/v1/movements/open", HttpMethod.POST,
                    new HttpEntity<>(Map.of("itemId", two.item()), headers), String.class).getStatusCode().value();
        })).toList();
        assertThat(calls.stream().map(CompletableFuture::join).sorted().toList()).containsExactly(201, 409);
        assertThat(zones(two)).containsExactly(1, 0, 0, 0);
    }

    @Test
    void receiptChecksExpiryAndReason() {
        String token = tokenOf("ASSISTANT");
        Drug d = drug();
        var ok = new HashMap<String, Object>(Map.of("productId", d.product(), "lotNo", "R1", "qty", 6));
        fails("/movements/receive", token, ok, 400, "E-EXPIRY-REQUIRED");
        ok.put("expiry", TODAY.minusDays(1).toString());
        fails("/movements/receive", token, ok, 409, "E-BATCH-EXPIRED");
        ok.put("expiry", TODAY.plusDays(179).toString());
        fails("/movements/receive", token, ok, 400, "E-REASON-REQUIRED");
        ok.put("shortReason", "缺貨先收");
        post("/movements/receive", token, ok, 201);
        ok.remove("shortReason");
        ok.put("expiry", TODAY.plusDays(180).toString());
        post("/movements/receive", token, ok, 201);
        assertThat(zones(d)).containsExactly(0, 0, 0, 12);
        // 助理可沖銷自己當日的入庫，不可開新罐
        post("/movements/" + lastMovement(d) + "/reverse", token, null, 201);
        assertThat(zones(d)).containsExactly(0, 0, 0, 6);
        post("/movements/open", token, Map.of("itemId", d.item()), 403);
        post("/movements/init", token, batch(d.product(), FAR, 0, 0, 1, 0), 403);
    }

    @Test
    void expiredStandbyJarMustBeDisposed() {
        String token = tokenOf("DISPENSER");
        Drug d = drug();
        post("/movements/init", token, batch(d.product(), TODAY.minusDays(1), 0, 1, 0, 0), 201);
        var good = batch(d.product(), FAR, 0, 0, 2, 0);
        good.put("lotNo", "L2");
        post("/movements/init", token, good, 201);
        fails("/movements/open", token, Map.of("itemId", d.item()), 409, "E-BATCH-EXPIRED");
        fails("/movements/refill", token, Map.of("itemId", d.item()), 409, "E-SPOT-OCCUPIED");
        long expired = db.sql("SELECT id FROM inventory.batch WHERE product_id = ? AND lot_no = 'L1'")
                .param(d.product()).query(Long.class).single();
        fails("/movements/transfer", token, Map.of("batchId", expired, "from", "S", "to", "B", "qty", 1),
                409, "E-BATCH-EXPIRED");
        fails("/disposals", token, Map.of("batchId", expired, "zone", "S", "qty", 1, "reason", " "), 400, "E-REASON-REQUIRED");
        fails("/disposals", token, Map.of("batchId", expired, "zone", "S", "qty", 2, "reason", "過期"), 409, "數量已變動");
        post("/disposals", token, Map.of("batchId", expired, "zone", "S", "qty", 1, "reason", "過期"), 201);
        assertThat(db.sql("SELECT count(*) FROM core.audit_log WHERE action = 'DISPOSE' AND entity_id = ?")
                .param(String.valueOf(expired)).query(Long.class).single()).isEqualTo(1);
        post("/movements/refill", token, Map.of("itemId", d.item()), 201);
        assertThat(zones(d)).containsExactly(0, 1, 1, 0);
    }

    @Test
    void limitsTransferAndBackdate() {
        String token = tokenOf("DISPENSER");
        Drug d = stocked(1, 1, 0, 4);
        fails("/movements/init", token, batch(d.product(), FAR, 0, 1, 0, 0), 409, "E-SPOT-OCCUPIED");
        long id = db.sql("SELECT id FROM inventory.batch WHERE product_id = ?").param(d.product())
                .query(Long.class).single();
        post("/movements/transfer", token, Map.of("batchId", id, "from", "C", "to", "B", "qty", 2), 201);
        fails("/movements/transfer", token, Map.of("batchId", id, "from", "C", "to", "B", "qty", 3),
                409, "E-STOCK-NEGATIVE");
        fails("/movements/transfer", token, Map.of("batchId", id, "from", "A", "to", "B", "qty", 1),
                400, "E-ZONE-INVALID");
        assertThat(zones(d)).containsExactly(1, 1, 2, 2);

        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Taipei")).truncatedTo(ChronoUnit.MINUTES);
        fails("/movements/open", token, Map.of("itemId", d.item(), "occurredAt", now.plusHours(1).toString()),
                400, "未來");
        fails("/movements/open", token, Map.of("itemId", d.item(), "occurredAt", now.minusHours(73).toString()),
                400, "補登");
        post("/movements/open", token, Map.of("itemId", d.item(), "occurredAt", now.minusHours(2).toString()), 201);
        var first = request(HttpMethod.GET, "/api/v1/movements", token, null, null, 200).get(0);
        assertThat(first.get("backdated").asBoolean()).isTrue();
        var stock = request(HttpMethod.GET, "/api/v1/stock", token, null, null, 200);
        assertThat(stock.get("items").size()).isPositive();
    }

    /** 期初模式是全域且不可重開，這個測試結束後還原參數供其他測試使用。 */
    @Test
    void closedInitModeRejectsInit() {
        Drug d = drug();
        var owner = owner();
        owner.update("UPDATE core.sys_param SET value = 'false' WHERE key = 'init.mode_open'");
        try {
            fails("/movements/init", tokenOf("DISPENSER"), batch(d.product(), FAR, 0, 0, 1, 0), 409, "E-INIT-CLOSED");
        } finally {
            owner.update("UPDATE core.sys_param SET value = 'true' WHERE key = 'init.mode_open'");
        }
    }

    /** 期初模式是全域參數，其他測試類別可能關掉它。 */
    @BeforeEach
    void openInitMode() {
        owner().update("UPDATE core.sys_param SET value = 'true' WHERE key = 'init.mode_open'");
    }

    private JdbcTemplate owner() {
        return new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
    }

    @Test
    void reversalCannotStockDeactivatedProducts() {
        String token = tokenOf("DISPENSER");
        String pharmacist = tokenOf("PHARMACIST");
        Drug d = stocked(0, 1, 0, 0);
        long batch = db.sql("SELECT id FROM inventory.batch WHERE product_id = ?").param(d.product())
                .query(Long.class).single();
        post("/disposals", token, Map.of("batchId", batch, "zone", "S", "qty", 1, "reason", "破損"), 201);
        long disposal = lastMovement(d);
        request(HttpMethod.POST, "/api/v1/products/" + d.product() + "/deactivate", pharmacist, null, null, 200);
        fails("/movements/" + disposal + "/reverse", token, null, 409, "已停用");
        assertThat(zones(d)).containsExactly(0, 0, 0, 0);
    }

    @Test
    void sameKeyWithDifferentContentIsRejectedAndReplayKeepsResult() {
        String token = tokenOf("DISPENSER");
        Drug d = drug();
        String key = UUID.randomUUID().toString();
        var body = batch(d.product(), FAR, 0, 0, 1, 0);
        var first = request(HttpMethod.POST, "/api/v1/movements/init", token, key, body, 201);
        var again = request(HttpMethod.POST, "/api/v1/movements/init", token, key, body, 201);
        assertThat(again.get("movementId").asLong()).isEqualTo(first.get("movementId").asLong());
        assertThat(again.get("unopened").asInt()).isEqualTo(1);
        body.put("qtyB", 5);
        request(HttpMethod.POST, "/api/v1/movements/init", token, key, body, 409);
        assertThat(zones(d)).containsExactly(0, 0, 1, 0);
    }

    @Test
    void reversalPermissions() {
        Drug d = drug();
        var receipt = Map.of("productId", d.product(), "lotNo", "R1", "qty", 2, "expiry", FAR.toString(),
                "supplier", "示範盤商");
        post("/movements/receive", tokenOf("DISPENSER"), receipt, 201);
        long move = lastMovement(d);
        post("/movements/" + move + "/reverse", tokenOf("ASSISTANT"), null, 403); // T-RB-4 他人的入庫
        var row = request(HttpMethod.GET, "/api/v1/movements", tokenOf("DISPENSER"), null, null, 200).get(0);
        assertThat(row.get("supplier").asText()).isEqualTo("示範盤商");
        // T-RB-6：前一日的異動。帳本不可改，測試用擁有者暫停觸發器
        owner().execute("ALTER TABLE inventory.stock_movement DISABLE TRIGGER stock_movement_append_only");
        try {
            owner().update("UPDATE inventory.stock_movement SET recorded_at = recorded_at - interval '1 day' WHERE id = ?",
                    move);
        } finally {
            owner().execute("ALTER TABLE inventory.stock_movement ENABLE TRIGGER stock_movement_append_only");
        }
        post("/movements/" + move + "/reverse", tokenOf("DISPENSER"), null, 403);
        post("/movements/" + move + "/reverse", tokenOf("PHARMACIST"), null, 201);
        assertThat(zones(d)).containsExactly(0, 0, 0, 0);
    }

    @Test
    void expiredBatchesStayOutOfDispensing() {
        String token = tokenOf("DISPENSER");
        Drug d = drug();
        post("/movements/init", token, batch(d.product(), TODAY.minusDays(1), 0, 0, 2, 0), 201);
        var today = batch(d.product(), TODAY, 0, 0, 0, 1);
        today.put("lotNo", "L2");
        post("/movements/init", token, today, 201);
        // 補位跳過過期批（T-IR4-2），效期等於今天可開（T-IR4-3）
        post("/movements/refill", token, Map.of("itemId", d.item()), 201);
        assertThat(zones(d)).containsExactly(0, 1, 2, 0);
        post("/movements/open", token, Map.of("itemId", d.item()), 201);
        long expired = db.sql("SELECT id FROM inventory.batch WHERE product_id = ? AND lot_no = 'L1'")
                .param(d.product()).query(Long.class).single();
        post("/movements/transfer", token, Map.of("batchId", expired, "from", "B", "to", "C", "qty", 1), 201);
        fails("/movements/" + lastMovement(d) + "/reverse", token, null, 409, "E-BATCH-EXPIRED");
        assertThat(zones(d)).containsExactly(1, 0, 1, 1);
    }

    @Test
    void concurrentRefillSucceedsOnce() {
        String token = tokenOf("DISPENSER");
        Drug d = stocked(0, 0, 3, 0);
        var calls = List.of(1, 2).stream().map(n -> CompletableFuture.supplyAsync(() -> {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(token);
            headers.set("Idempotency-Key", UUID.randomUUID().toString());
            return http.exchange("/api/v1/movements/refill", HttpMethod.POST,
                    new HttpEntity<>(Map.of("itemId", d.item()), headers), String.class).getStatusCode().value();
        })).toList();
        assertThat(calls.stream().map(CompletableFuture::join).sorted().toList()).containsExactly(201, 409);
        assertThat(zones(d)).containsExactly(0, 1, 2, 0);
    }

}
