package com.driveflow.modules.vehicle;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * 车辆位置与状态的唯一写入口，供调度、还车入库、后台维护等链路注入调用。
 * 位置变更只更新字段，不记历史；状态变更按「关闭旧记录、追加新记录」保留历史。
 * 调用方负责先锁定车辆行（如 {@code SELECT ... FOR UPDATE}），本类不重复加锁。
 */
@Component
public class VehicleLifecycle {
    private final JdbcClient db;

    public VehicleLifecycle(JdbcClient db) {
        this.db = db;
    }

    /** 把车辆迁到目标门店。 */
    public void relocate(long vehicleId, long toStoreId) {
        if (db.sql("SELECT id FROM store WHERE id=?").param(toStoreId).query(Long.class).optional().isEmpty())
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_STORE");
        requireUpdated(db.sql("UPDATE vehicle SET current_store_id=? WHERE id=?")
                .params(toStoreId, vehicleId).update());
    }

    /** 转为维保，并保留状态历史。 */
    public void enterMaintenance(long vehicleId) {
        changeStatus(vehicleId, VehicleData.Status.MAINTENANCE);
    }

    /** 修改状态：关闭当前有效记录，再追加一条新记录。 */
    public void changeStatus(long vehicleId, VehicleData.Status next) {
        requireUpdated(db.sql("UPDATE vehicle SET status=? WHERE id=?").params(next.name(), vehicleId).update());
        db.sql("""
                UPDATE vehicle_status_history
                SET valid_to=GREATEST(NOW(3),valid_from + INTERVAL 1000 MICROSECOND)
                WHERE vehicle_id=? AND valid_to IS NULL
                """).param(vehicleId).update();
        db.sql("INSERT INTO vehicle_status_history(vehicle_id,status,valid_from) VALUES (?,?,NOW(3))")
                .params(vehicleId, next.name()).update();
    }

    private static void requireUpdated(int rows) {
        if (rows == 0) throw new ResponseStatusException(NOT_FOUND, "VEHICLE_NOT_FOUND");
    }
}
