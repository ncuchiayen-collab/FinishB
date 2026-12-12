package tcm.core;

import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ParamService {
    private static final Map<String, Pattern> FORMATS = Map.of(
            "expiry.alert_days", Pattern.compile("[1-9]\\d{0,3}(,[1-9]\\d{0,3}){0,4}"),
            "expiry.min_days_on_receipt", Pattern.compile("\\d{1,4}"),
            "par.default_target", Pattern.compile("\\d{1,3}"),
            "movement.backdate_hours", Pattern.compile("\\d{1,4}"),
            "init.mode_open", Pattern.compile("true|false"));

    private final JdbcClient db;
    private final AuditService audit;

    ParamService(JdbcClient db, AuditService audit) {
        this.db = db;
        this.audit = audit;
    }

    /** 讀取並鎖住參數到交易結束，避免讀完之後立刻被改掉。 */
    public String lockedValue(String key) {
        return db.sql("SELECT value FROM core.sys_param WHERE key = ? FOR SHARE")
                .param(key).query(String.class).single();
    }

    @Transactional
    public void update(long actorId, String key, String value) {
        Pattern format = FORMATS.get(key);
        if (format == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "沒有這個參數");
        }
        if (value == null || !format.matcher(value).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "參數值格式不正確");
        }
        // 列鎖：避免兩人同時修改造成稽核的前值不實，也避免期初模式被併發重開
        String before = db.sql("SELECT value FROM core.sys_param WHERE key = ? FOR UPDATE")
                .param(key).query(String.class).single();
        if (key.equals("init.mode_open") && before.equals("false") && value.equals("true")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "E-INIT-CLOSED：期初模式關閉後不可重開");
        }
        db.sql("UPDATE core.sys_param SET value = ?, updated_by = ?, updated_at = now() WHERE key = ?")
                .params(value, actorId, key).update();
        audit.record(actorId, "UPDATE", "sys_param", key, Map.of("value", before), Map.of("value", value));
    }
}
