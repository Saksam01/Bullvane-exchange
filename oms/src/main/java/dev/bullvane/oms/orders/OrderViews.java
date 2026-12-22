package dev.bullvane.oms.orders;

import dev.bullvane.oms.api.Dtos.OrderView;
import dev.bullvane.oms.common.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.springframework.jdbc.core.RowMapper;

/** Maps an {@code orders} row (selected with {@link #COLUMNS}) to its API view. */
public final class OrderViews {

    public static final String COLUMNS = """
            id, symbol, side, type, tif, price_ticks, qty, filled_qty, notional, status, reason,
            reserved, reserve_asset, created_at, updated_at, cancel_requested_at""";

    public static final RowMapper<OrderView> MAPPER = OrderViews::map;

    private OrderViews() {
    }

    private static OrderView map(ResultSet rs, int n) throws SQLException {
        String type = rs.getString("type");
        long priceTicks = rs.getLong("price_ticks");
        String asset = rs.getString("reserve_asset");
        long reserved = rs.getLong("reserved");
        return new OrderView(
                rs.getLong("id"), rs.getString("symbol"), rs.getString("side"), type, rs.getString("tif"),
                "MARKET".equals(type) ? null : Money.ticksToRupees(priceTicks),
                rs.getLong("qty"), rs.getLong("filled_qty"),
                Money.averagePrice(rs.getLong("notional"), rs.getLong("filled_qty")),
                rs.getString("status"), rs.getString("reason"),
                Money.INR.equals(asset) ? Money.paiseToRupees(reserved) : Long.toString(reserved), asset,
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(),
                rs.getTimestamp("cancel_requested_at") != null);
    }
}
