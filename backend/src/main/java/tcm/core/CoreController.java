package tcm.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
class CoreController {

    record Login(String username, String password) {}
    record NewUser(String username, String password, String displayName, Set<String> roles) {}
    record ParamValue(String value) {}
    record Param(String key, String value, String description) {}

    private final UserService users;
    private final TokenService tokens;
    private final ParamService params;
    private final JdbcClient db;

    CoreController(UserService users, TokenService tokens, ParamService params, JdbcClient db) {
        this.users = users;
        this.tokens = tokens;
        this.params = params;
        this.db = db;
    }

    @PostMapping("/auth/login")
    Map<String, Object> login(@RequestBody Login body) {
        if (body.username() == null || body.password() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "帳號或密碼錯誤");
        }
        UserService.User user = users.authenticate(body.username(), body.password())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "帳號或密碼錯誤"));
        return Map.of("token", tokens.issue(user.id()), "user", user);
    }

    @GetMapping("/auth/me")
    UserService.User me(@AuthenticationPrincipal UserService.User user) {
        return user;
    }

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> createUser(@AuthenticationPrincipal UserService.User actor, @RequestBody NewUser body) {
        return Map.of("id", users.create(actor.id(), body.username(), body.password(), body.displayName(), body.roles()));
    }

    @GetMapping("/users")
    List<UserService.Account> accounts() {
        return users.accounts();
    }

    @GetMapping("/params")
    List<Param> listParams() {
        return db.sql("SELECT key, value, description FROM core.sys_param ORDER BY key").query(Param.class).list();
    }

    @PutMapping("/params/{key}")
    @Transactional
    void updateParam(@AuthenticationPrincipal UserService.User actor, @PathVariable String key,
                     @RequestBody ParamValue body) {
        params.update(actor.id(), key, body.value());
    }
}
