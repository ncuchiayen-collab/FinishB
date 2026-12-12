package tcm.catalog;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipInputStream;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 匯入藥品與廠牌品項（spec-020 §5）：只讀值、含公式的列不收、逐列獨立交易、已存在的列略過。
 * 匯入的品項一律 PENDING。
 */
@Service
public class ImportService {

    public record Failure(int row, String reason) {}
    public record Report(int created, int skipped, List<Failure> failed) {}

    private record Row(int number, List<String> cells, boolean formula) {
        String cell(int i) {
            return i < cells.size() ? cells.get(i).strip() : "";
        }
    }

    private static final int COLUMNS = 8; // 藥名,類型,炮製,注音,製造商,商品名稱,包裝規格,單位
    private static final int MAX_ROWS = 2000;
    private static final long MAX_UNZIPPED = 10L * 1024 * 1024; // 2000 列的活頁簿遠小於此

    private final CatalogService catalog;
    private final TransactionTemplate tx;

    ImportService(CatalogService catalog, PlatformTransactionManager transactions) {
        this.catalog = catalog;
        this.tx = new TransactionTemplate(transactions);
    }

    public Report run(long actor, String filename, byte[] content) {
        String name = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        List<Row> rows;
        if (name.endsWith(".xlsx")) rows = readExcel(content);
        else if (name.endsWith(".csv")) rows = readCsv(decode(content));
        else throw bad("只接受 .csv 或 .xlsx");
        if (rows.isEmpty() || !rows.get(0).cell(0).equals("藥名")) {
            throw bad("第一列需為標題：藥名、類型、炮製、注音、製造商、商品名稱、包裝規格、單位");
        }
        if (rows.size() > MAX_ROWS + 1) throw bad("一次最多匯入 " + MAX_ROWS + " 列");

        int created = 0;
        int skipped = 0;
        List<Failure> failed = new ArrayList<>();
        for (Row row : rows.subList(1, rows.size())) {
            if (row.cells().stream().allMatch(String::isBlank) && !row.formula()) continue;
            if (row.formula()) {
                failed.add(new Failure(row.number(), "含公式，只接受值"));
                continue;
            }
            try {
                if (Boolean.TRUE.equals(tx.execute(status -> importRow(actor, row)))) created++;
                else skipped++;
            } catch (ResponseStatusException e) {
                failed.add(new Failure(row.number(), e.getReason()));
            } catch (DataAccessException e) {
                failed.add(new Failure(row.number(), "資料格式不符，無法寫入"));
            }
        }
        return new Report(created, skipped, failed);
    }

    /** 回傳是否新增了任何資料。任何欄位有誤即整列回滾。 */
    private boolean importRow(long actor, Row row) {
        String itemName = row.cell(0);
        String type = switch (row.cell(1)) {
            case "單方" -> "EXTRACT_SINGLE";
            case "複方" -> "EXTRACT_FORMULA";
            default -> throw bad("類型請填「單方」或「複方」");
        };
        boolean changed = false;
        var item = catalog.findItem(itemName, type, row.cell(2));
        long itemId;
        if (item.isPresent()) {
            if (!item.get().active()) throw bad("藥品已停用");
            itemId = item.get().id();
        } else {
            itemId = catalog.createItem(actor,
                    new CatalogService.NewItem(itemName, type, row.cell(2), row.cell(3), null, null)).id();
            changed = true;
        }

        String maker = row.cell(4), trade = row.cell(5), size = row.cell(6), unit = row.cell(7);
        if ((maker + trade + size + unit).isEmpty()) return changed;
        if (maker.isEmpty() || trade.isEmpty() || size.isEmpty() || unit.isEmpty()) {
            throw bad("廠牌品項需同時填寫製造商、商品名稱、包裝規格、單位");
        }
        long makerId = catalog.findManufacturer(maker)
                .orElseThrow(() -> bad("製造商「" + maker + "」尚未建立")).id();
        BigDecimal packSize;
        try {
            packSize = new BigDecimal(size);
        } catch (NumberFormatException e) {
            throw bad("包裝規格不是數字（單位請填在「單位」欄）");
        }
        var existing = catalog.itemOfProduct(makerId, trade, packSize, unit);
        if (existing.isPresent()) {
            if (existing.get() != itemId) throw bad("同一廠牌商品已對應到其他藥品");
            return changed;
        }
        catalog.createProduct(actor,
                new CatalogService.NewProduct(itemId, makerId, trade, packSize, unit, null));
        return true;
    }

    /** UTF-8 不合法時視為 Big5（繁中版 Excel 另存 CSV 的預設）。 */
    private static String decode(byte[] content) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            text = new String(content, Charset.forName("MS950"));
        }
        return text.startsWith("﻿") ? text.substring(1) : text;
    }

    private static List<Row> readCsv(String text) {
        List<Row> rows = new ArrayList<>();
        List<String> cells = new ArrayList<>();
        var cell = new StringBuilder();
        boolean quoted = false;
        int line = 1, start = 1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') line++;
            if (quoted) {
                if (c != '"') cell.append(c);
                else if (i + 1 < text.length() && text.charAt(i + 1) == '"') cell.append(text.charAt(++i));
                else quoted = false;
            } else if (c == '"' && cell.isEmpty()) {
                quoted = true;
            } else if (c == ',') {
                cells.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n') {
                cells.add(cell.toString());
                cell.setLength(0);
                if (cells.stream().anyMatch(v -> !v.isBlank())) rows.add(csvRow(start, cells));
                cells = new ArrayList<>();
                start = line;
                if (rows.size() > MAX_ROWS + 1) return rows; // 超量即停，由呼叫端拒絕
            } else if (c != '\r') {
                cell.append(c);
            }
        }
        if (quoted) throw bad("CSV 引號沒有成對");
        if (!cell.isEmpty() || !cells.isEmpty()) {
            cells.add(cell.toString());
            rows.add(csvRow(start, cells));
        }
        return rows;
    }

    private static Row csvRow(int number, List<String> cells) {
        return new Row(number, cells, cells.stream().anyMatch(v -> v.strip().startsWith("=")));
    }

    /** 開檔前先量解壓後大小，避免小檔案解開後耗盡記憶體。 */
    private static void checkUnzippedSize(byte[] content) {
        long total = 0;
        var buffer = new byte[8192];
        try (var zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            while (zip.getNextEntry() != null) {
                for (int n; (n = zip.read(buffer)) > 0; ) {
                    total += n;
                    if (total > MAX_UNZIPPED) throw bad("Excel 內容太大，請分批匯入");
                }
            }
        } catch (IOException e) {
            throw bad("無法讀取 Excel 檔");
        }
    }

    private static List<Row> readExcel(byte[] content) {
        checkUnzippedSize(content);
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(content))) {
            Sheet sheet = book.getSheetAt(0);
            var format = new DataFormatter(); // 不帶公式計算器：公式永遠不會被執行
            List<Row> rows = new ArrayList<>();
            for (int r = 0; r <= sheet.getLastRowNum() && rows.size() <= MAX_ROWS + 1; r++) {
                var source = sheet.getRow(r);
                List<String> cells = new ArrayList<>(COLUMNS);
                boolean formula = false;
                for (int c = 0; c < COLUMNS; c++) {
                    Cell value = source == null ? null : source.getCell(c);
                    if (value != null && value.getCellType() == CellType.FORMULA) {
                        formula = true;
                        cells.add("");
                    } else {
                        cells.add(value == null ? "" : text(value, format));
                    }
                }
                // 只有格式的空白列不計入上限
                if (formula || cells.stream().anyMatch(v -> !v.isBlank())) rows.add(new Row(r + 1, cells, formula));
            }
            return rows;
        } catch (Exception e) {
            throw bad("無法讀取 Excel 檔");
        }
    }

    /** 數值取原始值，不受儲存格顯示格式（小數位、千分位）影響。 */
    private static String text(Cell cell, DataFormatter format) {
        return cell.getCellType() == CellType.NUMERIC
                ? BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString()
                : format.formatCellValue(cell);
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(BAD_REQUEST, message);
    }
}
