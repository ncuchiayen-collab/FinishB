package tcm.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class AuditService {
    private final JdbcClient db;
    private final ObjectMapper json;

    AuditService(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    /** 與呼叫端同一交易：業務成功才留紀錄，紀錄失敗則業務回滾。 */
    public void record(Long actorId, String action, String entity, String entityId, Object before, Object after) {
        record(actorId, action, entity, entityId, before, after, null);
    }

    public void record(Long actorId, String action, String entity, String entityId, Object before, Object after,
                       String reason) {
        db.sql("""
                INSERT INTO core.audit_log(actor_id, action, entity, entity_id, before, after, reason)
                VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)""")
                .params(Arrays.asList(actorId, action, entity, entityId, write(before), write(after), reason))
                .update();
    }

    private String write(Object value) {
        try {
            return value == null ? null : json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
