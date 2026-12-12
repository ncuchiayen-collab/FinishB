package tcm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;

/** E0：S0.2 角色授權、S0.3 帳本防護（T-IR1、T-IR2-3、T-IR6 之資料庫層）。 */
class FoundationTest extends AbstractIT {

    private long anyBatch() {
        long maker = db.sql("INSERT INTO catalog.manufacturer(name) VALUES (md5(random()::text)) RETURNING id")
                .query(Long.class).single();
        long item = db.sql("""
                INSERT INTO catalog.item(std_name, zhuyin_key, item_type)
                VALUES (md5(random()::text), 'ㄍ', 'EXTRACT_SINGLE') RETURNING id""").query(Long.class).single();
        long product = db.sql("""
                INSERT INTO catalog.product(item_id, manufacturer_id, trade_name, pack_size, pack_unit)
                VALUES (?, ?, 'x', 1, 'g') RETURNING id""").params(item, maker).query(Long.class).single();
        return fixtureBatch(product);
    }

    @Test
    void devLoginDoesNotExistUnlessEnabled() {
        assertThat(call(HttpMethod.POST, "/api/v1/auth/dev-login", null, Map.of("username", "demo-pharmacist")))
                .isIn(401, 404);
    }

    @Test
    void healthIsPublicAndOtherApisNeedLogin() {
        assertThat(call(HttpMethod.GET, "/actuator/health", null, null)).isEqualTo(200);
        assertThat(call(HttpMethod.GET, "/api/v1/params", null, null)).isEqualTo(401);
        assertThat(call(HttpMethod.GET, "/api/v1/params", "not-a-token", null)).isEqualTo(401);
        assertThat(call(HttpMethod.POST, "/api/v1/auth/login", null,
                Map.of("username", "admin", "password", "wrong-password"))).isEqualTo(401);
    }

    /** 有權限者通過授權後因缺 Idempotency-Key 得 400，無權限者在授權層即 403。 */
    @Test
    void postingPermissionsFollowTheMatrix() {
        record Case(String role, int open, int receive) {}
        for (Case c : List.of(new Case("DISPENSER", 400, 400), new Case("PHARMACIST", 400, 400),
                new Case("ASSISTANT", 403, 400), new Case("MANAGER", 403, 403), new Case("ADMIN", 403, 403))) {
            String token = tokenOf(c.role());
            assertThat(call(HttpMethod.POST, "/api/v1/movements/open", token, Map.of())).as(c.role() + " open").isEqualTo(c.open());
            assertThat(call(HttpMethod.POST, "/api/v1/movements/receive", token, Map.of())).as(c.role() + " receive").isEqualTo(c.receive());
            assertThat(call(HttpMethod.POST, "/api/v1/movements/1/reverse", token, Map.of())).as(c.role() + " reverse").isEqualTo(c.receive());
            assertThat(call(HttpMethod.POST, "/api/v1/movements/transfer", token, Map.of())).as(c.role() + " transfer").isEqualTo(c.open());
        }
    }

    @Test
    void onlyAdminCreatesUsers() {
        Map<String, Object> body = Map.of("username", "new-one", "password", PASSWORD,
                "displayName", "新人", "roles", List.of("DISPENSER"));
        assertThat(call(HttpMethod.POST, "/api/v1/users", tokenOf("MANAGER"), body)).isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/users", tokenOf("ADMIN"), body)).isEqualTo(201);
        assertThat(call(HttpMethod.POST, "/api/v1/users", tokenOf("ADMIN"), body)).isEqualTo(409);
    }

    @Test
    void deactivatedUserLosesAccessImmediately() {
        users.create(null, "leaver", PASSWORD, "離職者", Set.of("DISPENSER"));
        String token = (String) http.postForEntity("/api/v1/auth/login",
                Map.of("username", "leaver", "password", PASSWORD), Map.class).getBody().get("token");
        assertThat(call(HttpMethod.GET, "/api/v1/auth/me", token, null)).isEqualTo(200);
        db.sql("UPDATE core.app_user SET active = false WHERE username = 'leaver'").update();
        assertThat(call(HttpMethod.GET, "/api/v1/auth/me", token, null)).isEqualTo(401);
    }

    @Test
    void paramsAreManagerOnlyValidatedAndAudited() {
        String manager = tokenOf("MANAGER");
        String path = "/api/v1/params/movement.backdate_hours";
        assertThat(call(HttpMethod.PUT, path, tokenOf("DISPENSER"), Map.of("value", "48"))).isEqualTo(403);
        assertThat(call(HttpMethod.PUT, path, manager, Map.of("value", "abc"))).isEqualTo(400);
        assertThat(call(HttpMethod.PUT, path, manager, Map.of("value", "48"))).isEqualTo(200);
        assertThat(db.sql("SELECT after->>'value' FROM core.audit_log WHERE entity_id = 'movement.backdate_hours'")
                .query(String.class).list()).contains("48");

        String init = "/api/v1/params/init.mode_open";
        assertThat(call(HttpMethod.PUT, init, manager, Map.of("value", "false"))).isEqualTo(200);
        assertThat(call(HttpMethod.PUT, init, manager, Map.of("value", "true"))).isEqualTo(409);
    }

    @Test
    void ledgerAndAuditCannotBeChangedByAppOrOwner() throws Exception {
        tokenOf("DISPENSER");
        db.sql("""
                INSERT INTO inventory.stock_movement(move_type, batch_id, to_location_id, qty, actor_id, occurred_at)
                SELECT 'RCV', ?, 1, 6, id, now() FROM core.app_user WHERE username = 'admin'""").param(anyBatch()).update();

        for (String sql : List.of("UPDATE inventory.stock_movement SET qty = 1",
                "DELETE FROM inventory.stock_movement", "TRUNCATE inventory.stock_movement",
                "UPDATE core.audit_log SET action = 'x'", "DELETE FROM core.audit_log", "TRUNCATE core.audit_log")) {
            // 第一層：執行期帳號無權限
            assertThatThrownBy(() -> db.sql(sql).update()).as("app " + sql).rootCause().hasMessageContaining("permission denied");
            // 第二層：即使是資料表擁有者也被觸發器擋下
            try (var conn = PG.createConnection(""); var st = conn.createStatement()) {
                assertThatThrownBy(() -> st.execute(sql)).as("owner " + sql).hasMessageContaining("IR-1");
            }
        }
    }

    @Test
    void errorResponsesDoNotLeakSql() {
        ResponseEntity<String> res = http.postForEntity("/api/v1/auth/login",
                Map.of("username", "a\u0000", "password", PASSWORD), String.class);
        assertThat(res.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(String.valueOf(res.getBody())).doesNotContain("SQL", "app_user");
    }

    @Test
    void databaseRejectsNegativeStockAndMissingReason() {
        long batch = anyBatch();
        db.sql("INSERT INTO inventory.stock_balance(batch_id, location_id, qty) VALUES (?, 8, 1)").param(batch).update();
        assertThatThrownBy(() -> db.sql("UPDATE inventory.stock_balance SET qty = -1 WHERE batch_id = ?").param(batch).update())
                .rootCause().hasMessageContaining("check constraint");
        assertThatThrownBy(() -> db.sql("INSERT INTO inventory.stock_balance(batch_id, location_id, qty) VALUES (9, 9, -1)").update())
                .rootCause().hasMessageContaining("check constraint");
        assertThatThrownBy(() -> db.sql("""
                INSERT INTO inventory.stock_movement(move_type, batch_id, from_location_id, qty, reason, actor_id, occurred_at)
                SELECT 'DSP', 1, 1, 1, '  ', id, now() FROM core.app_user WHERE username = 'admin'""").update())
                .rootCause().hasMessageContaining("check constraint");
    }
}
