package tcm.catalog;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tcm.core.AuditService;

/** 主資料（spec-020）。只停用不刪除（IR-8）；對應與可替代性只由藥師確認（IR-5）。 */
@Service
public class CatalogService {

    public record Item(long id, String code, String name, String type, String processing, String zhuyin,
                       String category, String note, boolean active, int maxInUse, int maxStandby) {}
    /** 使用中、原位待用的罐數上限。 */
    public record Limits(Long itemId, Integer maxInUse, Integer maxStandby) {}
    public record NewItem(String name, String type, String processing, String zhuyin, String category, String note) {}
    public record ItemEdit(String zhuyin, String category, String note) {}
    public record Created(long id, String code, List<String> similar) {}
    public record Manufacturer(long id, String name, boolean active) {}
    public record Product(long id, long itemId, String itemName, String processing, long manufacturerId,
                          String manufacturer, String tradeName, BigDecimal packSize, String packUnit,
                          String mappingStatus, boolean substitutable, boolean active) {}
    public record NewProduct(Long itemId, Long manufacturerId, String tradeName, BigDecimal packSize,
                             String packUnit, String barcode) {}

    private static final Set<String> TYPES = Set.of("HERB", "EXTRACT_SINGLE", "EXTRACT_FORMULA");
    private static final String SYMBOLS = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄧㄨㄩㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ";
    private static final String ITEM_COLUMNS = "id, code, std_name AS name, item_type AS type, processing, "
            + "zhuyin_key AS zhuyin, category, note, active, max_in_use, max_standby";

    private final JdbcClient db;
    private final AuditService audit;
    private final ZhuyinService zhuyin;
    private final StockQuery stock;

    CatalogService(JdbcClient db, AuditService audit, ZhuyinService zhuyin, StockQuery stock) {
        this.db = db;
        this.audit = audit;
        this.zhuyin = zhuyin;
        this.stock = stock;
    }

    // ---- 標準藥品 ----

    /** 單方在前、複方在後，各自依注音符號順序（非 Unicode 順序：ㄧㄨㄩ 排在韻母之前）。 */
    public List<Item> items() {
        Comparator<Item> order = Comparator.<Item, Boolean>comparing(i -> i.type().equals("EXTRACT_FORMULA"))
                .thenComparing(i -> sortKey(i.zhuyin()))
                .thenComparing(Item::name).thenComparing(Item::processing);
        return db.sql("SELECT " + ITEM_COLUMNS + " FROM catalog.item").query(Item.class).list()
                .stream().sorted(order).toList();
    }

    static String sortKey(String zhuyin) {
        var key = new StringBuilder(zhuyin.length());
        for (char c : zhuyin.toCharArray()) {
            key.append((char) ('0' + SYMBOLS.indexOf(c) + 1)); // 空白得 '0'，排在任何符號之前
        }
        return key.toString();
    }

    public Optional<Item> findItem(String name, String type, String processing) {
        return db.sql("SELECT " + ITEM_COLUMNS
                        + " FROM catalog.item WHERE std_name = ? AND item_type = ? AND processing = ?")
                .params(normalize(name), type, processing(processing)).query(Item.class).optional();
    }

    @Transactional
    public Created createItem(long actor, NewItem in) {
        String name = readable(required(normalize(in.name()), "藥名", 50));
        if (in.type() == null || !TYPES.contains(in.type())) throw error(BAD_REQUEST, "類型不正確");
        String processing = processing(in.processing());
        if (processing.length() > 20) throw error(BAD_REQUEST, "炮製最多 20 字");
        String key = blankToNull(in.zhuyin());
        if (key == null) {
            var found = zhuyin.lookup(name);
            if (found.key() == null) {
                throw error(BAD_REQUEST, "缺注音：「" + String.join("、", found.missing()) + "」不在注音表，請填寫注音欄");
            }
            key = found.key();
        }
        key = checkZhuyin(key);
        List<String> similar = db.sql("""
                        SELECT std_name || CASE WHEN processing = '' THEN '' ELSE '（' || processing || '）' END
                        FROM catalog.item WHERE strpos(std_name, ?) > 0 OR strpos(?, std_name) > 0
                        ORDER BY std_name LIMIT 5""")
                .params(name, name).query(String.class).list();
        long id = db.sql("""
                        INSERT INTO catalog.item(std_name, zhuyin_key, item_type, processing, category, note, created_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING id""")
                .params(Arrays.asList(name, key, in.type(), processing,
                        optional(in.category(), "分類", 50), optional(in.note(), "備註", 500), actor))
                .query(Long.class).optional()
                .orElseThrow(() -> error(CONFLICT, "這個藥品已經存在（藥名、類型、炮製相同）"));
        String code = db.sql("SELECT code FROM catalog.item WHERE id = ?").param(id).query(String.class).single();
        audit.record(actor, "CREATE", "item", String.valueOf(id), null,
                Map.of("name", name, "type", in.type(), "processing", processing, "zhuyin", key));
        return new Created(id, code, similar);
    }

    @Transactional
    public void editItem(long actor, long id, ItemEdit in) {
        Item before = lockItem(id, "FOR UPDATE");
        String key = checkZhuyin(required(in.zhuyin(), "注音", 200));
        db.sql("UPDATE catalog.item SET zhuyin_key = ?, category = ?, note = ? WHERE id = ?")
                .params(Arrays.asList(key, optional(in.category(), "分類", 50), optional(in.note(), "備註", 500), id)).update();
        audit.record(actor, "UPDATE", "item", String.valueOf(id), before, in);
    }

    public Limits limits(long itemId) {
        return db.sql("SELECT id AS item_id, max_in_use, max_standby FROM catalog.item WHERE id = ?")
                .param(itemId).query(Limits.class).optional()
                .orElseThrow(() -> error(NOT_FOUND, "找不到藥品"));
    }

    @Transactional
    public void setLimits(long actor, List<Limits> rows) {
        if (rows == null || rows.size() > 2000) throw error(BAD_REQUEST, "資料不正確");
        for (Limits row : rows.stream().sorted(Comparator.comparing(Limits::itemId)).toList()) {
            if (row.itemId() == null || !validLimit(row.maxInUse()) || !validLimit(row.maxStandby())) {
                throw error(BAD_REQUEST, "罐數上限需為 1～20 的整數");
            }
            lockItemForStock(row.itemId());
            Limits before = limits(row.itemId());
            if (before.equals(row)) continue;
            db.sql("UPDATE catalog.item SET max_in_use = ?, max_standby = ? WHERE id = ?")
                    .params(row.maxInUse(), row.maxStandby(), row.itemId()).update();
            audit.record(actor, "UPDATE", "item_limits", String.valueOf(row.itemId()), before, row);
        }
    }

    private static boolean validLimit(Integer value) {
        return value != null && value >= 1 && value <= 20;
    }

    @Transactional
    public void setItemActive(long actor, long id, boolean active) {
        Item before = lockItem(id, "FOR UPDATE");
        if (before.active() == active) return;
        if (!active && exists("SELECT 1 FROM catalog.product WHERE item_id = ? AND active", id)) {
            throw error(CONFLICT, "請先停用它底下的廠牌品項");
        }
        setActive("catalog.item", actor, id, active);
    }

    // ---- 製造商 ----

    public List<Manufacturer> manufacturers() {
        return db.sql("SELECT id, name, active FROM catalog.manufacturer ORDER BY name")
                .query(Manufacturer.class).list();
    }

    public Optional<Manufacturer> findManufacturer(String name) {
        return db.sql("SELECT id, name, active FROM catalog.manufacturer WHERE name = ?")
                .param(normalize(name)).query(Manufacturer.class).optional();
    }

    @Transactional
    public long createManufacturer(long actor, String rawName) {
        String name = readable(required(normalize(rawName), "製造商名稱", 60));
        long id = db.sql("""
                        INSERT INTO catalog.manufacturer(name, created_by) VALUES (?, ?)
                        ON CONFLICT DO NOTHING RETURNING id""")
                .params(name, actor).query(Long.class).optional()
                .orElseThrow(() -> error(CONFLICT, "這個製造商已經存在"));
        audit.record(actor, "CREATE", "manufacturer", String.valueOf(id), null, Map.of("name", name));
        return id;
    }

    @Transactional
    public void setManufacturerActive(long actor, long id, boolean active) {
        boolean current = lockActive("catalog.manufacturer", id, "FOR UPDATE", "找不到製造商");
        if (current == active) return;
        if (!active && exists("SELECT 1 FROM catalog.product WHERE manufacturer_id = ? AND active", id)) {
            throw error(CONFLICT, "請先停用這家製造商的品項");
        }
        setActive("catalog.manufacturer", actor, id, active);
    }

    // ---- 廠牌品項 ----

    public List<Product> products() {
        return db.sql("""
                        SELECT p.id, p.item_id, i.std_name AS item_name, i.processing, p.manufacturer_id,
                               m.name AS manufacturer, p.trade_name, p.pack_size, p.pack_unit,
                               p.mapping_status, p.substitutable, p.active
                        FROM catalog.product p
                        JOIN catalog.item i ON i.id = p.item_id
                        JOIN catalog.manufacturer m ON m.id = p.manufacturer_id
                        ORDER BY i.std_name, m.name, p.trade_name""")
                .query(Product.class).list();
    }

    /** 同一製造商＋商品名稱＋包裝視為同一品項；回傳它對應的藥品。 */
    public Optional<Long> itemOfProduct(long manufacturerId, String tradeName, BigDecimal packSize, String packUnit) {
        return db.sql("""
                        SELECT item_id FROM catalog.product
                        WHERE manufacturer_id = ? AND trade_name = ? AND pack_size = ? AND pack_unit = ?""")
                .params(manufacturerId, tradeName.strip(), packSize, packUnit.strip())
                .query(Long.class).optional();
    }

    @Transactional
    public long createProduct(long actor, NewProduct in) {
        if (in.itemId() == null || in.manufacturerId() == null) throw error(BAD_REQUEST, "藥品與製造商必填");
        String trade = readable(required(in.tradeName(), "商品名稱", 100)); // 原樣保留包裝上的名稱
        String unit = required(in.packUnit(), "包裝單位", 10);
        if (unit.matches(".*[0-9０-９.].*")) throw error(BAD_REQUEST, "包裝單位不可含數字，請分開填規格與單位");
        BigDecimal size = in.packSize();
        if (size == null || size.signum() <= 0 || size.stripTrailingZeros().scale() > 2
                || size.compareTo(new BigDecimal("99999999")) > 0) {
            throw error(BAD_REQUEST, "包裝規格需為正數，最多兩位小數");
        }
        // 鎖住上層主資料，避免同時被停用
        if (!lockItem(in.itemId(), "FOR SHARE").active()) throw error(CONFLICT, "藥品已停用");
        if (!lockActive("catalog.manufacturer", in.manufacturerId(), "FOR SHARE", "找不到製造商")) {
            throw error(CONFLICT, "製造商已停用");
        }
        long id = db.sql("""
                        INSERT INTO catalog.product(item_id, manufacturer_id, trade_name, pack_size, pack_unit,
                                                    barcode, created_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING id""")
                .params(Arrays.asList(in.itemId(), in.manufacturerId(), trade, size, unit,
                        optional(in.barcode(), "條碼", 50), actor))
                .query(Long.class).optional()
                .orElseThrow(() -> error(CONFLICT, "這個廠牌品項已經存在"));
        audit.record(actor, "CREATE", "product", String.valueOf(id), null, in);
        return id;
    }

    @Transactional
    public void setProductActive(long actor, long id, boolean active) {
        record Parents(long itemId, long manufacturerId) {}
        Parents parents = db.sql("SELECT item_id, manufacturer_id FROM catalog.product WHERE id = ?")
                .param(id).query(Parents.class).optional()
                .orElseThrow(() -> error(NOT_FOUND, "找不到品項"));
        // 取鎖順序固定為 藥品 → 製造商 → 品項
        boolean parentsActive = !active || (lockItem(parents.itemId(), "FOR SHARE").active()
                & lockActive("catalog.manufacturer", parents.manufacturerId(), "FOR SHARE", "找不到製造商"));
        boolean current = lockActive("catalog.product", id, "FOR UPDATE", "找不到品項");
        if (current == active) return;
        if (!parentsActive) throw error(CONFLICT, "請先啟用它的藥品與製造商");
        // E2 入庫須對品項列取 FOR SHARE，此檢查才不會與併發入庫交錯
        if (!active && stock.hasStock(id)) throw error(CONFLICT, "尚有庫存，不能停用");
        setActive("catalog.product", actor, id, active);
    }

    /** 藥師整批確認：全部成功或全部不動，每筆各留稽核。 */
    @Transactional
    public int confirm(long actor, List<Long> ids, boolean substitutable) {
        if (ids == null || ids.isEmpty() || ids.size() > 500 || ids.stream().anyMatch(java.util.Objects::isNull)) {
            throw error(BAD_REQUEST, "請勾選 1～500 筆品項");
        }
        int changed = 0;
        for (long id : ids.stream().distinct().sorted().toList()) { // 固定順序取鎖避免死結
            Mapping before = lockMapping(id);
            if (!before.active()) throw error(CONFLICT, "已停用的品項不能確認");
            if (before.mappingStatus().equals("CONFIRMED") && before.substitutable() == substitutable) continue;
            db.sql("""
                    UPDATE catalog.product SET mapping_status = 'CONFIRMED', substitutable = ?,
                           confirmed_by = ?, confirmed_at = now() WHERE id = ?""")
                    .params(substitutable, actor, id).update();
            audit.record(actor, "CONFIRM", "product", String.valueOf(id), before,
                    Map.of("mappingStatus", "CONFIRMED", "substitutable", substitutable));
            changed++;
        }
        return changed;
    }

    /** 撤回確認：回到 PENDING 並取消可替代。目標量的停用通知於 E3 目標量建立後處理。 */
    @Transactional
    public void revoke(long actor, long id, String rawReason) {
        String reason = required(rawReason, "撤回原因", 200);
        Mapping before = lockMapping(id);
        if (!before.mappingStatus().equals("CONFIRMED")) throw error(CONFLICT, "這個品項尚未確認");
        db.sql("""
                UPDATE catalog.product SET mapping_status = 'PENDING', substitutable = false,
                       confirmed_by = NULL, confirmed_at = NULL WHERE id = ?""")
                .param(id).update();
        audit.record(actor, "REVOKE", "product", String.valueOf(id), before,
                Map.of("mappingStatus", "PENDING", "substitutable", false), reason);
    }

    // ---- 供庫存模組使用（須在呼叫端的交易內）----

    /** 鎖住藥品列，讓同一藥品的庫存作業依序進行。取鎖順序固定為 藥品 → 品項。 */
    public void lockItemForStock(long itemId) {
        lockItem(itemId, "FOR NO KEY UPDATE");
    }

    /** 鎖住品項與藥品為啟用狀態直到交易結束，回傳是否都啟用。 */
    public boolean lockProductForStock(long productId) {
        return lockActive("catalog.product", productId, "FOR SHARE", "找不到品項");
    }

    // ---- 共用 ----

    private record Mapping(String mappingStatus, boolean substitutable, boolean active) {}

    private Mapping lockMapping(long id) {
        return db.sql("SELECT mapping_status, substitutable, active FROM catalog.product WHERE id = ? FOR UPDATE")
                .param(id).query(Mapping.class).optional()
                .orElseThrow(() -> error(NOT_FOUND, "找不到品項"));
    }

    private Item lockItem(long id, String lock) {
        return db.sql("SELECT " + ITEM_COLUMNS + " FROM catalog.item WHERE id = ? " + lock)
                .param(id).query(Item.class).optional()
                .orElseThrow(() -> error(NOT_FOUND, "找不到藥品"));
    }

    /** table 與 lock 只接受本類別內的常數字串。 */
    private boolean lockActive(String table, long id, String lock, String notFound) {
        return db.sql("SELECT active FROM " + table + " WHERE id = ? " + lock)
                .param(id).query(Boolean.class).optional()
                .orElseThrow(() -> error(NOT_FOUND, notFound));
    }

    private void setActive(String table, long actor, long id, boolean active) {
        db.sql("UPDATE " + table + " SET active = ? WHERE id = ?").params(active, id).update();
        audit.record(actor, active ? "ACTIVATE" : "DEACTIVATE", table.substring(table.indexOf('.') + 1),
                String.valueOf(id), Map.of("active", !active), Map.of("active", active));
    }

    private boolean exists(String query, long id) {
        return db.sql("SELECT EXISTS(" + query + ")").param(id).query(Boolean.class).single();
    }

    private String checkZhuyin(String key) {
        String value = key.strip().replaceAll("\\s+", " ");
        if (!value.chars().allMatch(c -> c == ' ' || SYMBOLS.indexOf(c) >= 0)) {
            throw error(BAD_REQUEST, "注音只能填注音符號（不含聲調），音節間可空格");
        }
        return value;
    }

    /** 藥名、製造商、炮製的全形半形差異不應造成兩筆資料。 */
    static String normalize(String value) {
        return value == null ? "" : Normalizer.normalize(value, Normalizer.Form.NFKC).strip();
    }

    private static String processing(String value) {
        String p = normalize(value);
        return p.equals("未標示") ? "" : p;
    }

    private static String required(String value, String label, int max) {
        String v = value == null ? "" : value.strip();
        if (v.isEmpty() || v.length() > max || v.indexOf('\0') >= 0) {
            throw error(BAD_REQUEST, label + "必填，最多 " + max + " 字");
        }
        return v;
    }

    /** 轉碼失敗會留下 ? 或 U+FFFD；名稱建立後不能改，直接拒絕。 */
    private static String readable(String value) {
        if (value.indexOf('?') >= 0 || value.indexOf('\uFFFD') >= 0) {
            throw error(BAD_REQUEST, "名稱含無法辨識的字元：" + value);
        }
        return value;
    }

    private static String optional(String value, String label, int max) {
        String v = blankToNull(value);
        if (v != null && (v.length() > max || v.indexOf('\0') >= 0)) {
            throw error(BAD_REQUEST, label + "最多 " + max + " 字");
        }
        return v;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static ResponseStatusException error(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
