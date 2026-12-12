package tcm;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/** 全新資料庫且開啟開發用免登入時，系統管理員仍要建立。 */
@SpringBootTest(properties = "tcm.dev-login=true")
class FreshStartTest {

    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("test-init.sql");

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
        r.add("ADMIN_INITIAL_PASSWORD", () -> "test-only-password");
    }

    @Autowired JdbcClient db;

    @Test
    void adminAndDemoAccountsBothExist() {
        assertThat(db.sql("SELECT username FROM core.app_user ORDER BY username").query(String.class).list())
                .contains("admin", "demo-dispenser", "demo-pharmacist");
    }
}
