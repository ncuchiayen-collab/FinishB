package tcm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.util.LinkedMultiValueMap;
import tcm.catalog.ZhuyinService;

/** E1：S1.1～S1.5（spec-020）。 */
class CatalogTest extends AbstractIT {

    @Autowired ZhuyinService zhuyin;
    private final ObjectMapper json = new ObjectMapper();

    private JsonNode post(String path, String token, Object body, int expected) throws IOException {
        ResponseEntity<String> res = send(HttpMethod.POST, path, token, body);
        assertThat(res.getStatusCode().value()).as(path + " " + res.getBody()).isEqualTo(expected);
        return json.readTree(res.getBody() == null ? "{}" : res.getBody());
    }

    private static String unique(String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }

    private long newItem(String token, String name, String processing) throws IOException {
        return post("/api/v1/items", token, Map.of("name", name, "type", "EXTRACT_SINGLE",
                "processing", processing, "zhuyin", "ㄍㄢ ㄘㄠ"), 201).get("id").asLong();
    }

    private long newProduct(String token, long itemId) throws IOException {
        long maker = post("/api/v1/manufacturers", token, Map.of("name", unique("示範藥廠")), 201).get("id").asLong();
        return post("/api/v1/products", token, Map.of("itemId", itemId, "manufacturerId", maker,
                "tradeName", "示範濃縮散", "packSize", 200, "packUnit", "g"), 201).get("id").asLong();
    }

    private int auditCount(String action, long productId) {
        return db.sql("SELECT count(*) FROM core.audit_log WHERE entity = 'product' AND action = ? AND entity_id = ?")
                .params(action, String.valueOf(productId)).query(Integer.class).single();
    }

    @Test
    void sameNameWithDifferentProcessingIsADifferentItem() throws IOException {
        String token = tokenOf("DISPENSER");
        String name = unique("甘草");
        newItem(token, name, "生");
        JsonNode second = post("/api/v1/items", token, Map.of("name", name, "type", "EXTRACT_SINGLE",
                "processing", "炙", "zhuyin", "ㄍㄢ ㄘㄠ"), 201);
        assertThat(second.get("similar").toString()).contains(name + "（生）");
        post("/api/v1/items", token, Map.of("name", " " + name + " ", "type", "EXTRACT_SINGLE",
                "processing", "炙", "zhuyin", "ㄍㄢ ㄘㄠ"), 409);
        post("/api/v1/items", tokenOf("ASSISTANT"), Map.of("name", unique("甘草"), "type", "EXTRACT_SINGLE"), 403);
    }

    @Test
    void zhuyinIsFilledFromTheTableAndSortedInBopomofoOrder() throws IOException {
        String token = tokenOf("DISPENSER");
        for (String drug : List.of("甘草", "當歸", "半夏", "桔梗", "紅花", "黃耆", "炙甘草湯", "麻子仁丸", "銀翹散",
                "五苓散", "防風", "荊芥", "連翹", "金銀花", "麥門冬", "加味逍遙散", "葛根湯", "龍膽瀉肝湯",
                "獨活寄生湯", "平胃散", "保和丸", "藿香正氣散", "辛夷清肺湯", "血府逐瘀湯", "補中益氣湯",
                "六味地黃丸", "黃柏", "延胡索", "板藍根", "蒲公英", "川芎茶調散", "朱砂安神丸", "玉屏風散", "天麻鉤藤飲",
                "鎮肝熄風湯", "普濟消毒飲", "王不留行", "止嗽散", "清營湯", "真武湯", "固經丸", "縮泉丸", "排膿散")) {
            assertThat(zhuyin.lookup(drug).missing()).as(drug).isEmpty();
        }
        assertThat(zhuyin.lookup("黃柏").key()).isEqualTo("ㄏㄨㄤ ㄅㄛ");
        for (var e : Map.of("生薑", "ㄕㄥ ㄐㄧㄤ", "青皮", "ㄑㄧㄥ ㄆㄧ", "訶子", "ㄏㄜ ㄗ",
                "皂角", "ㄗㄠ ㄐㄧㄠ", "萱草", "ㄒㄩㄢ ㄘㄠ").entrySet()) {
            assertThat(zhuyin.lookup(e.getKey()).key()).as(e.getKey()).isEqualTo(e.getValue());
        }
        // 不帶注音建立時，存入的是表帶出的值
        long auto = post("/api/v1/items", token, Map.of("name", "薄荷", "type", "EXTRACT_SINGLE",
                "processing", unique("p")), 201).get("id").asLong();
        assertThat(db.sql("SELECT zhuyin_key FROM catalog.item WHERE id = ?").param(auto)
                .query(String.class).single()).isEqualTo("ㄅㄛ ㄏㄜ");
        post("/api/v1/items", token, Map.of("name", "罕見𠀋", "type", "EXTRACT_SINGLE"), 400);

        // 同一聲母下，ㄧ 排在 ㄚ 之前（注音順序，非 Unicode 順序）
        String first = unique("排序甲"), second = unique("排序乙");
        for (var e : Map.of(second, "ㄅㄚ", first, "ㄅㄧ").entrySet()) {
            post("/api/v1/items", token, Map.of("name", e.getKey(), "type", "EXTRACT_SINGLE", "zhuyin", e.getValue()), 201);
        }
        List<String> names = new ArrayList<>();
        json.readTree(send(HttpMethod.GET, "/api/v1/items", token, null).getBody())
                .forEach(n -> names.add(n.get("name").asText()));
        assertThat(names.indexOf(first)).isLessThan(names.indexOf(second));
    }

    @Test
    void onlyPharmacistConfirmsAndEveryProductIsAudited() throws IOException {
        String dispenser = tokenOf("DISPENSER"), pharmacist = tokenOf("PHARMACIST");
        long item = newItem(dispenser, unique("藥"), "");
        List<Long> ids = List.of(newProduct(dispenser, item), newProduct(dispenser, item), newProduct(dispenser, item));
        var body = Map.of("ids", ids, "substitutable", true);

        post("/api/v1/products/confirm", dispenser, body, 403);
        post("/api/v1/products/confirm", tokenOf("ADMIN"), body, 403);
        // 任一筆不存在則整批不動
        post("/api/v1/products/confirm", pharmacist, Map.of("ids", List.of(ids.get(0), 999999L), "substitutable", true), 404);
        assertThat(auditCount("CONFIRM", ids.get(0))).isZero();

        assertThat(post("/api/v1/products/confirm", pharmacist, body, 200).get("confirmed").asInt()).isEqualTo(3);
        for (long id : ids) assertThat(auditCount("CONFIRM", id)).isEqualTo(1);

        post("/api/v1/products/" + ids.get(0) + "/revoke", pharmacist, Map.of("reason", " "), 400);
        post("/api/v1/products/" + ids.get(0) + "/revoke", pharmacist, Map.of("reason", "標示有誤"), 200);
        assertThat(db.sql("SELECT mapping_status || substitutable::text FROM catalog.product WHERE id = ?")
                .param(ids.get(0)).query(String.class).single()).isEqualTo("PENDINGfalse");
    }

    @Test
    void productWithStockCannotBeDeactivatedAndNothingIsDeletable() throws IOException {
        String dispenser = tokenOf("DISPENSER"), pharmacist = tokenOf("PHARMACIST");
        long item = newItem(dispenser, unique("藥"), "");
        long product = newProduct(dispenser, item);
        long batch = fixtureBatch(product);
        db.sql("INSERT INTO inventory.stock_balance(batch_id, location_id, qty) VALUES (?, 7, 2)").param(batch).update();

        post("/api/v1/products/" + product + "/deactivate", dispenser, null, 403);
        post("/api/v1/products/" + product + "/deactivate", pharmacist, null, 409);
        post("/api/v1/items/" + item + "/deactivate", pharmacist, null, 409);
        db.sql("UPDATE inventory.stock_balance SET qty = 0 WHERE batch_id = ?").param(batch).update();
        post("/api/v1/products/" + product + "/deactivate", pharmacist, null, 200);
        post("/api/v1/items/" + item + "/deactivate", pharmacist, null, 200);
        post("/api/v1/products/" + product + "/activate", pharmacist, null, 409); // 藥品仍停用

        // IR-5、IR-8：執行期帳號不能改藥名，也不能刪除主資料
        for (String sql : List.of("UPDATE catalog.item SET std_name = 'x'", "UPDATE catalog.item SET processing = 'x'",
                "DELETE FROM catalog.item", "DELETE FROM catalog.product", "DELETE FROM catalog.manufacturer")) {
            assertThatThrownBy(() -> db.sql(sql).update()).as(sql).rootCause().hasMessageContaining("permission denied");
        }
        assertThat(call(HttpMethod.DELETE, "/api/v1/items/" + item, pharmacist, null)).isEqualTo(403);
    }

    private JsonNode upload(String token, String filename, byte[] content) throws IOException {
        var file = new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return filename;
            }
        };
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("file", file);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<String> res = http.exchange("/api/v1/imports", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return json.readTree(res.getBody());
    }

    @Test
    void importKeepsGoodRowsAndReportsBadOnes() throws IOException {
        String token = tokenOf("DISPENSER");
        String maker = unique("匯入藥廠"), trade = unique("商品"), good = unique("匯入"), bad = unique("壞列");
        post("/api/v1/manufacturers", token, Map.of("name", maker), 201);
        String csv = """
                藥名,類型,炮製,注音,製造商,商品名稱,包裝規格,單位
                %1$s,單方,,ㄍㄢ,%2$s,"%3$s,瓶裝",200,g
                %1$s,單方,,ㄍㄢ,%2$s,"%3$s,瓶裝",200,g
                %4$s,單方,,ㄍㄢ,不存在的藥廠,商品,200,g
                =1+1,單方,,ㄍㄢ,,,,
                %4$s,飲片,,ㄍㄢ,,,,
                """.formatted(good, maker, trade, bad);

        // 以 Big5 編碼上傳（繁中版 Excel 的 CSV 預設）
        JsonNode report = upload(token, "a.csv", csv.getBytes(Charset.forName("MS950")));
        assertThat(report.get("created").asInt()).isEqualTo(1);
        assertThat(report.get("skipped").asInt()).isEqualTo(1);
        assertThat(report.get("failed").findValuesAsText("row")).containsExactly("4", "5", "6");
        assertThat(db.sql("SELECT count(*) FROM catalog.item WHERE std_name = ?").param(bad)
                .query(Integer.class).single()).as("失敗列整列回滾").isZero();
        assertThat(db.sql("SELECT mapping_status FROM catalog.product WHERE trade_name = ?")
                .param(trade + ",瓶裝").query(String.class).single()).isEqualTo("PENDING");

        var out = new ByteArrayOutputStream();
        try (var book = new XSSFWorkbook()) {
            var sheet = book.createSheet();
            String[] head = {"藥名", "類型", "炮製", "注音", "製造商", "商品名稱", "包裝規格", "單位"};
            var first = sheet.createRow(0);
            for (int i = 0; i < head.length; i++) first.createCell(i).setCellValue(head[i]);
            var ok = sheet.createRow(1);
            ok.createCell(0).setCellValue(unique("表格"));
            ok.createCell(1).setCellValue("複方");
            ok.createCell(3).setCellValue("ㄊㄤ");
            ok.createCell(4).setCellValue(maker);
            ok.createCell(5).setCellValue("散劑");
            ok.createCell(6).setCellValue(200);
            ok.createCell(7).setCellValue("g");
            var formula = sheet.createRow(2);
            formula.createCell(0).setCellFormula("A2");
            formula.createCell(1).setCellValue("單方");
            book.write(out);
        }
        JsonNode sheetReport = upload(token, "b.xlsx", out.toByteArray());
        assertThat(sheetReport.get("created").asInt()).isEqualTo(1);
        assertThat(sheetReport.get("failed").findValuesAsText("row")).containsExactly("3");
    }

    @Test
    void masterDataPermissionsFollowTheMatrix() {
        for (String role : List.of("MANAGER", "ADMIN", "ASSISTANT")) {
            String token = tokenOf(role);
            for (String path : List.of("/api/v1/items", "/api/v1/manufacturers", "/api/v1/products", "/api/v1/imports")) {
                assertThat(call(HttpMethod.POST, path, token, Map.of())).as(role + " " + path).isEqualTo(403);
            }
            assertThat(call(HttpMethod.PUT, "/api/v1/items/1", token, Map.of())).as(role).isEqualTo(403);
        }
        for (String role : List.of("DISPENSER", "MANAGER", "ADMIN", "ASSISTANT")) {
            String token = tokenOf(role);
            for (String path : List.of("/api/v1/products/confirm", "/api/v1/products/1/revoke",
                    "/api/v1/products/1/activate", "/api/v1/items/1/activate",
                    "/api/v1/manufacturers/1/deactivate")) {
                assertThat(call(HttpMethod.POST, path, token, Map.of())).as(role + " " + path).isEqualTo(403);
            }
        }
    }

    @Test
    void badUnitsNamesAndOversizedWorkbooksAreRejected() throws IOException {
        String token = tokenOf("DISPENSER");
        long item = newItem(token, unique("藥"), "");
        long maker = post("/api/v1/manufacturers", token, Map.of("name", unique("藥廠")), 201).get("id").asLong();
        post("/api/v1/products", token, Map.of("itemId", item, "manufacturerId", maker,
                "tradeName", "散", "packSize", 20, "packUnit", "0"), 400);
        post("/api/v1/items", token, Map.of("name", "壞?名", "type", "EXTRACT_SINGLE", "zhuyin", "ㄅ"), 400);

        var out = new ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(out)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("big.xml"));
            zip.write(new byte[11 * 1024 * 1024]);
        }
        var file = new ByteArrayResource(out.toByteArray()) {
            @Override
            public String getFilename() {
                return "big.xlsx";
            }
        };
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("file", file);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        var res = http.exchange("/api/v1/imports", HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody()).contains("太大");
    }

}
