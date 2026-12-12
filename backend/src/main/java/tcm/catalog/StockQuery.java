package tcm.catalog;

/** 由 inventory 模組實作；catalog 不直接查庫存資料表。 */
public interface StockQuery {
    boolean hasStock(long productId);
}
