package tcm.core;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Order(1)
public class UserService implements ApplicationRunner {

    public static final Set<String> ROLES = Set.of("DISPENSER", "PHARMACIST", "MANAGER", "ADMIN", "ASSISTANT");

    public record User(long id, String username, String displayName, List<String> roles) {}

    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final String initialAdminPassword;
    /** 帳號不存在時也做一次雜湊比對，避免以回應時間猜帳號。 */
    private final String dummyHash;

    UserService(JdbcClient db, PasswordEncoder encoder, AuditService audit,
                @Value("${tcm.admin-initial-password}") String initialAdminPassword) {
        this.db = db;
        this.encoder = encoder;
        this.audit = audit;
        this.initialAdminPassword = initialAdminPassword;
        this.dummyHash = encoder.encode("no-such-user");
    }

    /** 沒有任何系統管理員帳號時建立一個。 */
    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        long admins = db.sql("SELECT count(*) FROM core.user_role WHERE role = 'ADMIN'").query(Long.class).single();
        if (admins == 0 && !initialAdminPassword.isBlank()) {
            create(null, "admin", initialAdminPassword, "系統管理員", Set.of("ADMIN"));
        }
    }

    public Optional<User> authenticate(String username, String password) {
        record Row(long id, String hash) {}
        Optional<Row> row = db.sql("SELECT id, password_hash AS hash FROM core.app_user WHERE username = ? AND active")
                .param(username).query(Row.class).optional();
        boolean ok = encoder.matches(password, row.map(Row::hash).orElse(dummyHash));
        return ok ? row.flatMap(r -> findActive(r.id())) : Optional.empty();
    }

    /** 每次請求都重讀，停用或改角色立即生效。 */
    public Optional<User> findActive(long id) {
        record Row(String username, String displayName) {}
        return db.sql("SELECT username, display_name FROM core.app_user WHERE id = ? AND active")
                .param(id).query(Row.class).optional()
                .map(r -> new User(id, r.username(), r.displayName(),
                        db.sql("SELECT role FROM core.user_role WHERE user_id = ? ORDER BY role")
                                .param(id).query(String.class).list()));
    }

    public record Account(String displayName, List<String> roles) {}

    /** 啟用中的帳號（不含登入名稱與密碼）。 */
    public List<Account> accounts() {
        record Row(long id, String name) {}
        return db.sql("SELECT id, display_name AS name FROM core.app_user WHERE active ORDER BY id")
                .query(Row.class).list().stream()
                .map(r -> new Account(r.name(), db.sql("SELECT role FROM core.user_role WHERE user_id = ? ORDER BY role")
                        .param(r.id()).query(String.class).list())).toList();
    }

    public Map<Long, String> displayNames() {
        record Row(long id, String name) {}
        return db.sql("SELECT id, display_name AS name FROM core.app_user").query(Row.class).list()
                .stream().collect(Collectors.toMap(Row::id, Row::name));
    }

    @Transactional
    public long create(Long actorId, String username, String password, String displayName, Set<String> roles) {
        if (username == null || username.isBlank() || displayName == null || displayName.isBlank()) {
            throw bad("帳號與姓名必填");
        }
        // BCrypt 只取前 72 bytes，超過的部分會被忽略
        if (password == null || password.length() < 8 || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw bad("密碼需 8 字元以上且不超過 72 bytes");
        }
        if (roles == null || roles.isEmpty() || !roles.stream().allMatch(r -> r != null && ROLES.contains(r))) {
            throw bad("角色不正確");
        }
        Long id = db.sql("""
                        INSERT INTO core.app_user(username, password_hash, display_name, created_by)
                        VALUES (?, ?, ?, ?) ON CONFLICT (username) DO NOTHING RETURNING id""")
                .params(java.util.Arrays.asList(username, encoder.encode(password), displayName, actorId))
                .query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "帳號已存在"));
        roles.forEach(role -> db.sql("INSERT INTO core.user_role(user_id, role, created_by) VALUES (?, ?, ?)")
                .params(java.util.Arrays.asList(id, role, actorId)).update());
        audit.record(actorId, "CREATE", "app_user", String.valueOf(id), null,
                java.util.Map.of("username", username, "roles", roles.stream().sorted().toList()));
        return id;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
