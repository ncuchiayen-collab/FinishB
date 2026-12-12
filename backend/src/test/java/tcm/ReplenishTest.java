package tcm;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** spec-040 備藥叫貨、spec-030 §8 盤點。 */
class ReplenishTest extends AbstractIT {

    private static final String FAR = LocalDate.now().plusYears(2).toString();

    @Autowired ObjectMapper json;

    private record Drug(long item, long product, long maker) {}

    @BeforeEach
    void openInitMode() {
        new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()))
                .update("UPDATE core.sys_param SET value = 'true' WHERE key = 'init.mode_open'");
    }

    private String unique(String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }

    private JsonNode request(HttpMethod method, String path, String token, Object body, int expected) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        var res = http.exchange("/api/v1" + path, method, new HttpEntity<>(body, headers), String.class);
        assertThat(res.getStatusCode().value()).as(path + " " + res.getBody()).isEqualTo(expected);
        try {
            return res.getBody() == null ? null : json.readTree(res.getBody());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Drug drug(String token) {
        long item = request(HttpMethod.POST, "/items", token,
                Map.of("name", unique("藥"), "type", "EXTRACT_SINGLE", "zhuyin", "ㄅ"), 201).get("id").asLong();
        long maker = request(HttpMethod.POST, "/manufacturers", token, Map.of("name", unique("藥廠")), 201)
                .get("id").asLong();
        return new Drug(item, product(token, item, maker, "濃縮散"), maker);
    }

    private long product(String token, long item, long maker, String trade) {
        return request(HttpMethod.POST, "/products", token, Map.of("itemId", item, "manufacturerId", maker,
                "tradeName", trade, "packSize", 200, "packUnit", "g"), 201).get("id").asLong();
    }

    private void init(String token, long product, int s, int b, int c) {
        request(HttpMethod.POST, "/movements/init", token, Map.of("productId", product, "lotNo", "L1",
                "expiry", FAR, "qtyA", 0, "qtyS", s, "qtyB", b, "qtyC", c), 201);
    }

    private JsonNode scope(String token, long item, long product) {
        for (JsonNode n : request(HttpMethod.GET, "/reorder-suggestions", token, null, 200)) {
            if (n.get("itemId").asLong() == item && n.get("productId").asLong() == product) return n;
        }
        return null;
    }

    private void par(String token, long item, long product, int target, int point, int upTo, int expected) {
        request(HttpMethod.PUT, "/par-policies", token, Map.of("rows", List.of(Map.of("itemId", item,
                "productId", product, "target", target, "reorderPoint", point, "orderUpTo", upTo))), expected);
    }

    @Test
    void unconfirmedBrandsAreCountedSeparatelyUntilPharmacistConfirms() {
        String token = tokenOf("DISPENSER");
        Drug d = drug(token);
        long second = product(token, d.item(), d.maker(), "另一款");
        assertThat(scope(token, d.item(), d.product())).isNotNull();
        assertThat(scope(token, d.item(), second)).isNotNull();
        assertThat(scope(token, d.item(), 0)).isNull();
        request(HttpMethod.POST, "/products/confirm", tokenOf("PHARMACIST"),
                Map.of("ids", List.of(d.product(), second), "substitutable", true), 200);
        assertThat(scope(token, d.item(), 0)).isNotNull();
        assertThat(scope(token, d.item(), d.product())).isNull();
    }

    @Test
    void changingPoolingKeepsAReminderUntilParsAreSetAgain() {
        String token = tokenOf("DISPENSER");
        String assistant = tokenOf("ASSISTANT");
        Drug d = drug(token);
        request(HttpMethod.POST, "/products/confirm", tokenOf("PHARMACIST"),
                Map.of("ids", List.of(d.product()), "substitutable", true), 200);
        par(assistant, d.item(), 0, 3, 6, 12, 200);
        long second = product(token, d.item(), d.maker(), "新廠牌");
        var first = scope(token, d.item(), d.product());
        assertThat(first.get("needsPar").asBoolean()).isTrue();
        assertThat(first.get("previousPoint").asInt()).isEqualTo(6);
        assertThat(first.get("reorderPoint").asInt()).isZero(); // 不替人決定新數字（IR-7）
        assertThat(scope(token, d.item(), second).get("needsPar").asBoolean()).isTrue();
        par(assistant, d.item(), d.product(), 3, 6, 12, 200);
        par(assistant, d.item(), second, 0, 0, 0, 200); // 填 0 也算看過
        assertThat(scope(token, d.item(), d.product()).get("needsPar").asBoolean()).isFalse();
        assertThat(scope(token, d.item(), second).get("needsPar").asBoolean()).isFalse();
    }

    @Test
    void twoPeopleCountingTheSameShortageDeductItOnce() {
        String token = tokenOf("DISPENSER");
        String pharmacist = tokenOf("PHARMACIST");
        Drug d = drug(token);
        init(token, d.product(), 0, 0, 10);
        long batch = db.sql("SELECT id FROM inventory.batch WHERE product_id = ?").param(d.product())
                .query(Long.class).single();
        var counted = Map.of("batchId", batch, "zone", "C", "counted", 9);
        request(HttpMethod.PUT, "/stocktakes", token, counted, 200);
        request(HttpMethod.PUT, "/stocktakes", pharmacist, counted, 200);
        var post = Map.of("zone", "C", "reasons", Map.of(batch, "破損"));
        request(HttpMethod.POST, "/stocktakes/post", token, post, 200);
        assertThat(request(HttpMethod.GET, "/stocktakes?zone=C", pharmacist, null, 200).get(0)
                .get("needsRecount").asBoolean()).isTrue();
        request(HttpMethod.POST, "/stocktakes/post", pharmacist, post, 409);
        assertThat(db.sql("SELECT sum(qty)::int FROM inventory.stock_balance WHERE batch_id = ?").param(batch)
                .query(Integer.class).single()).isEqualTo(9);
    }

    @Test
    void eachDrugHasItsOwnJarLimits() {
        String token = tokenOf("DISPENSER");
        String pharmacist = tokenOf("PHARMACIST");
        Drug d = drug(token);
        var two = Map.of("rows", List.of(Map.of("itemId", d.item(), "maxInUse", 2, "maxStandby", 2)));
        request(HttpMethod.PUT, "/item-limits", token, two, 403);
        request(HttpMethod.PUT, "/item-limits", pharmacist,
                Map.of("rows", List.of(Map.of("itemId", d.item(), "maxInUse", 0, "maxStandby", 1))), 400);
        request(HttpMethod.PUT, "/item-limits", pharmacist, two, 200);
        init(token, d.product(), 2, 3, 0);
        var open = Map.of("itemId", d.item());
        request(HttpMethod.POST, "/movements/open", token, open, 201);
        request(HttpMethod.POST, "/movements/open", token, open, 201); // 第二罐使用中，不必先用完
        assertThat(jars(d, "A")).isEqualTo(2);
        request(HttpMethod.POST, "/movements/refill", token, open, 201);
        request(HttpMethod.POST, "/movements/refill", token, open, 201);
        request(HttpMethod.POST, "/movements/refill", token, open, 409);
        request(HttpMethod.POST, "/movements/open", token, open, 201); // 已達上限：記一罐用完再開
        assertThat(jars(d, "A")).isEqualTo(2);
        request(HttpMethod.POST, "/movements/empty", token, open, 201);
        assertThat(jars(d, "A")).isEqualTo(1);
        // 調低上限後仍可作業，只是不能再放進去
        request(HttpMethod.PUT, "/item-limits", pharmacist,
                Map.of("rows", List.of(Map.of("itemId", d.item(), "maxInUse", 1, "maxStandby", 1))), 200);
        request(HttpMethod.POST, "/movements/open", token, open, 201);
        assertThat(jars(d, "A")).isEqualTo(1);
        request(HttpMethod.POST, "/movements/refill", token, open, 201);
        request(HttpMethod.POST, "/movements/refill", token, open, 409);
    }

    private int jars(Drug d, String zone) {
        return db.sql("""
                        SELECT coalesce(sum(b.qty), 0)::int FROM inventory.stock_balance b
                        JOIN inventory.location l ON l.id = b.location_id JOIN inventory.batch t ON t.id = b.batch_id
                        WHERE t.product_id = ? AND l.zone = ?""")
                .params(d.product(), zone).query(Integer.class).single();
    }

    @Test
    void restockSuggestionsAndOrderMarks() {
        String token = tokenOf("DISPENSER");
        String assistant = tokenOf("ASSISTANT");
        Drug d = drug(token);
        init(token, d.product(), 1, 1, 1);
        par(token, d.item(), d.product(), 8, 5, 12, 403);
        par(assistant, d.item(), d.product(), 8, 5, 5, 400);
        par(assistant, d.item(), d.product(), 8, 5, 12, 200);
        assertThat(scope(token, d.item(), d.product()).get("suggested").asInt()).isEqualTo(9); // S3.4
        request(HttpMethod.POST, "/reorder-marks", assistant,
                Map.of("itemId", d.item(), "productId", d.product(), "qty", 9, "expectedInTransit", 0), 201);
        // 同一個畫面再按一次（或另一台裝置也按）不累加
        request(HttpMethod.POST, "/reorder-marks", assistant,
                Map.of("itemId", d.item(), "productId", d.product(), "qty", 9, "expectedInTransit", 0), 409);
        assertThat(scope(token, d.item(), d.product()).get("inTransit").asInt()).isEqualTo(9);
        assertThat(scope(token, d.item(), d.product()).get("suggested").asInt()).isZero();
        request(HttpMethod.POST, "/movements/receive", assistant, Map.of("productId", d.product(), "lotNo", "R2",
                "expiry", FAR, "qty", 4), 201);
        assertThat(scope(token, d.item(), d.product()).get("inTransit").asInt()).isEqualTo(5);

        // 中央 5 罐、上方 1 罐、目標 8：可補 5，超過目標被拒
        var order = Map.of("itemId", d.item(), "productId", d.product(), "qty", 8);
        request(HttpMethod.POST, "/restock", token, order, 409);
        request(HttpMethod.POST, "/restock", assistant, order, 403);
        request(HttpMethod.POST, "/restock", token,
                Map.of("itemId", d.item(), "productId", d.product(), "qty", 5), 201);
        var after = scope(token, d.item(), d.product());
        assertThat(after.get("spare").asInt()).isEqualTo(6);
        assertThat(after.get("central").asInt()).isZero();
        request(HttpMethod.DELETE, "/reorder-marks/" + d.item() + "/" + d.product(), assistant, null, 200);
        assertThat(scope(token, d.item(), d.product()).get("inTransit").asInt()).isZero();
    }

    @Test
    void stocktakePostsDifferenceFromTheMomentOfCounting() {
        String token = tokenOf("DISPENSER");
        Drug d = drug(token);
        init(token, d.product(), 1, 10, 0);
        long batch = db.sql("SELECT id FROM inventory.batch WHERE product_id = ?").param(d.product())
                .query(Long.class).single();
        // 只回報符不符合
        assertThat(request(HttpMethod.PUT, "/stocktakes", token,
                Map.of("batchId", batch, "zone", "B", "counted", 10), 200).get("differs").asBoolean()).isFalse();
        assertThat(request(HttpMethod.PUT, "/stocktakes", token,
                Map.of("batchId", batch, "zone", "B", "counted", 9), 200).get("differs").asBoolean()).isTrue();
        // 清點後又移走 1 罐：差額仍以清點當下為準（S5.2）
        request(HttpMethod.POST, "/movements/transfer", token,
                Map.of("batchId", batch, "from", "B", "to", "C", "qty", 1), 201);
        request(HttpMethod.POST, "/stocktakes/post", token, Map.of("zone", "B"), 400);
        request(HttpMethod.POST, "/stocktakes/post", token,
                Map.of("zone", "B", "reasons", Map.of(batch, "其他")), 400); // 選其他要寫理由
        assertThat(request(HttpMethod.POST, "/stocktakes/post", token, Map.of("zone", "B", "reasons", Map.of(batch, "其他：櫃子整理")), 200)
                .get("adjusted").asInt()).isEqualTo(1);
        assertThat(db.sql("""
                        SELECT sum(b.qty)::int FROM inventory.stock_balance b JOIN inventory.location l ON l.id = b.location_id
                        WHERE b.batch_id = ? AND l.zone = 'B'""").param(batch).query(Integer.class).single()).isEqualTo(8);
        request(HttpMethod.POST, "/stocktakes/post", token, Map.of("zone", "B", "reasons", Map.of(batch, "其他：櫃子整理")), 409);
        request(HttpMethod.GET, "/stocktakes?zone=B", tokenOf("ASSISTANT"), null, 403);
        request(HttpMethod.GET, "/users", token, null, 200);
    }

    private long batchOf(long product, String lot) {
        return db.sql("SELECT id FROM inventory.batch WHERE product_id = ? AND lot_no = ?")
                .params(product, lot).query(Long.class).single();
    }

    @Test
    void lastJarCanBeMarkedEmptyWithoutAStandbyAndReversed() {
        String token = tokenOf("DISPENSER");
        Drug d = drug(token);
        request(HttpMethod.POST, "/movements/init", token, Map.of("productId", d.product(), "lotNo", "E1",
                "expiry", FAR, "qtyA", 1, "qtyS", 0, "qtyB", 0, "qtyC", 0), 201);
        long movement = request(HttpMethod.POST, "/movements/empty", token, Map.of("itemId", d.item()), 201)
                .get("movementId").asLong();
        request(HttpMethod.POST, "/movements/empty", token, Map.of("itemId", d.item()), 409);
        request(HttpMethod.POST, "/movements/" + movement + "/reverse", token, null, 201);
        request(HttpMethod.POST, "/movements/empty", tokenOf("ASSISTANT"), Map.of("itemId", d.item()), 403);
    }

    @Test
    void onlyPharmacistCorrectsBatchAndDuplicatesAreRefused() {
        String token = tokenOf("DISPENSER");
        String pharmacist = tokenOf("PHARMACIST");
        Drug d = drug(token);
        init(token, d.product(), 0, 0, 2);
        request(HttpMethod.POST, "/movements/init", token, Map.of("productId", d.product(), "lotNo", "L2",
                "expiry", FAR, "qtyA", 0, "qtyS", 0, "qtyB", 0, "qtyC", 1), 201);
        long batch = batchOf(d.product(), "L2");
        String path = "/batches/" + batch + "/correct";
        var fix = Map.of("lotNo", "L3", "expiry", FAR, "reason", "打錯");
        request(HttpMethod.POST, path, token, fix, 403);
        request(HttpMethod.POST, path, pharmacist, Map.of("lotNo", "L3", "expiry", FAR), 400);
        request(HttpMethod.POST, path, pharmacist, Map.of("lotNo", "L1", "expiry", FAR, "reason", "打錯"), 409);
        request(HttpMethod.POST, path, pharmacist, fix, 200);
        assertThat(batchOf(d.product(), "L3")).isEqualTo(batch);
        request(HttpMethod.POST, "/disposals", token,
                Map.of("batchId", batch, "zone", "C", "qty", 1, "reason", "其他"), 400);
        request(HttpMethod.POST, "/disposals", token,
                Map.of("batchId", batch, "zone", "C", "qty", 1, "reason", "其他：標籤脫落"), 201);
    }

    @Test
    void restockTaskIsLockedAndLaterBatchNeedsReason() {
        String token = tokenOf("DISPENSER");
        String pharmacist = tokenOf("PHARMACIST");
        Drug d = drug(token);
        init(token, d.product(), 0, 0, 3);
        request(HttpMethod.POST, "/movements/init", token, Map.of("productId", d.product(), "lotNo", "LATE",
                "expiry", LocalDate.now().plusYears(3).toString(), "qtyA", 0, "qtyS", 0, "qtyB", 0, "qtyC", 3), 201);
        par(tokenOf("ASSISTANT"), d.item(), d.product(), 2, 0, 0, 200);
        var task = Map.of("itemId", d.item(), "productId", d.product());
        request(HttpMethod.POST, "/restock-claims", token, task, 201);
        assertThat(scope(token, d.item(), d.product()).get("claimedByMe").asBoolean()).isTrue();
        request(HttpMethod.POST, "/restock-claims", pharmacist, task, 409);
        var late = new java.util.HashMap<String, Object>(task);
        late.put("qty", 2);
        late.put("batchId", batchOf(d.product(), "LATE"));
        request(HttpMethod.POST, "/restock", pharmacist, late, 409); // 別人處理中
        request(HttpMethod.POST, "/restock", token, late, 400);      // 沒填原因
        late.put("reason", "早到期那批放在深處");
        request(HttpMethod.POST, "/restock", token, late, 201);
        var after = scope(token, d.item(), d.product());
        assertThat(after.get("spare").asInt()).isEqualTo(2);
        assertThat(after.get("claimedBy").isNull()).isTrue();
    }
}
