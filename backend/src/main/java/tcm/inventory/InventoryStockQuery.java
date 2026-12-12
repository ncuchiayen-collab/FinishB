package tcm.inventory;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tcm.catalog.StockQuery;

@Service
class InventoryStockQuery implements StockQuery {
    private final JdbcClient db;

    InventoryStockQuery(JdbcClient db) {
        this.db = db;
    }

    @Override
    public boolean hasStock(long productId) {
        return db.sql("""
                        SELECT EXISTS(SELECT 1 FROM inventory.stock_balance b
                        JOIN inventory.batch t ON t.id = b.batch_id WHERE t.product_id = ? AND b.qty > 0)""")
                .param(productId).query(Boolean.class).single();
    }
}
