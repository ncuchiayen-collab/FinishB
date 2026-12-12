package tcm.inventory;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 儲位固定為四區 × 單方／複方，由遷移建立，不提供管理畫面。 */
@RestController
@RequestMapping("/api/v1")
class LocationController {

    record Location(long id, String zone, String section, String code, boolean active) {}

    private final JdbcClient db;

    LocationController(JdbcClient db) {
        this.db = db;
    }

    @GetMapping("/locations")
    List<Location> locations() {
        return db.sql("SELECT id, zone, section, code, active FROM inventory.location ORDER BY id")
                .query(Location.class).list();
    }
}
