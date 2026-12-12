package tcm.core;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * 開發期免登入（2026-12-12 使用者要求暫不做登入畫面）。只有 tcm.dev-login=true 時才存在，預設關閉。
 * 只能換成下列虛構示範帳號，永遠不含系統管理員。上線前須移除並做登入畫面。
 */
@RestController
@RequestMapping("/api/v1/auth")
@ConditionalOnProperty(name = "tcm.dev-login", havingValue = "true")
@Order(2)
class DevLogin implements ApplicationRunner {

    record Demo(String username, String displayName, String role) {}
    record Request(String username) {}

    private static final List<Demo> DEMOS = List.of(
            new Demo("demo-dispenser", "陳調劑", "DISPENSER"),
            new Demo("demo-pharmacist", "林藥師", "PHARMACIST"),
            new Demo("demo-manager", "王管理者", "MANAGER"),
            new Demo("demo-assistant", "李助理", "ASSISTANT"));

    private final JdbcClient db;
    private final UserService users;
    private final TokenService tokens;

    DevLogin(JdbcClient db, UserService users, TokenService tokens) {
        this.db = db;
        this.users = users;
        this.tokens = tokens;
    }

    /** 示範帳號的密碼是丟棄式亂數，無法用一般登入進入。 */
    @Override
    public void run(ApplicationArguments args) {
        var random = new SecureRandom();
        for (Demo demo : DEMOS) {
            if (idOf(demo.username()) == null) {
                byte[] bytes = new byte[32];
                random.nextBytes(bytes);
                users.create(null, demo.username(), Base64.getEncoder().encodeToString(bytes),
                        demo.displayName(), Set.of(demo.role()));
            }
        }
    }

    @GetMapping("/dev-users")
    List<Demo> devUsers() {
        return DEMOS;
    }

    @PostMapping("/dev-login")
    Map<String, Object> devLogin(@RequestBody Request body) {
        if (DEMOS.stream().noneMatch(d -> d.username().equals(body.username()))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "不是示範帳號");
        }
        UserService.User user = users.findActive(idOf(body.username()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "示範帳號已停用"));
        var result = new LinkedHashMap<String, Object>();
        result.put("token", tokens.issue(user.id()));
        result.put("user", user);
        return result;
    }

    private Long idOf(String username) {
        return db.sql("SELECT id FROM core.app_user WHERE username = ?").param(username)
                .query(Long.class).optional().orElse(null);
    }
}
