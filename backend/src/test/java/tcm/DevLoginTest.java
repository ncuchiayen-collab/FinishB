package tcm;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.TestPropertySource;

/** 開發用免登入開啟時：只能換成示範帳號，不能取得管理員身分。 */
@TestPropertySource(properties = "tcm.dev-login=true")
class DevLoginTest extends AbstractIT {

    @Test
    void onlyDemoAccountsAndNeverAdmin() {
        assertThat(call(HttpMethod.POST, "/api/v1/auth/dev-login", null, Map.of("username", "admin"))).isEqualTo(404);
        var res = send(HttpMethod.POST, "/api/v1/auth/dev-login", null, Map.of("username", "demo-pharmacist"));
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).contains("PHARMACIST");
        assertThat(send(HttpMethod.GET, "/api/v1/auth/dev-users", null, null).getBody()).doesNotContain("ADMIN");
    }
}
