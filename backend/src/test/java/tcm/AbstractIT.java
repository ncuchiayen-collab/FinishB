package tcm;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import tcm.core.UserService;

/** 整合測試共用：真實 PostgreSQL，所有測試類別共用一個容器與資料庫。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class AbstractIT {

    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("test-init.sql");
    static final String PASSWORD = "test-only-password";

    static {
        PG.start();
        Runtime.getRuntime().addShutdownHook(new Thread(PG::stop));
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("DB_URL", PG::getJdbcUrl);
        r.add("DB_APP_PASSWORD", () -> "test-app-password");
        r.add("DB_OWNER_USER", PG::getUsername);
        r.add("DB_OWNER_PASSWORD", PG::getPassword);
        r.add("JWT_SECRET", () -> "test-secret-test-secret-test-secret");
        r.add("ADMIN_INITIAL_PASSWORD", () -> PASSWORD);
    }

    @Autowired TestRestTemplate http;
    @Autowired JdbcClient db;           // 執行期帳號 tcm_app
    @Autowired UserService users;

    String tokenOf(String role) {
        String name = role.toLowerCase() + "-u";
        if (role.equals("ADMIN")) {
            name = "admin";
        } else if (db.sql("SELECT count(*) FROM core.app_user WHERE username = ?").param(name)
                .query(Long.class).single() == 0) {
            users.create(null, name, PASSWORD, role, Set.of(role));
        }
        ResponseEntity<Map> res = http.postForEntity("/api/v1/auth/login",
                Map.of("username", name, "password", PASSWORD), Map.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        return (String) res.getBody().get("token");
    }

    ResponseEntity<String> send(HttpMethod method, String path, String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    int call(HttpMethod method, String path, String token, Object body) {
        return send(method, path, token, body).getStatusCode().value();
    }

    /** 直接建一個批次（入庫功能於 E2 實作）。 */
    long fixtureBatch(long productId) {
        return db.sql("""
                        INSERT INTO inventory.batch(product_id, lot_no, expiry_date)
                        VALUES (?, 'LOT-' || md5(random()::text), DATE '2030-01-01') RETURNING id""")
                .param(productId).query(Long.class).single();
    }
}
