package com.driveflow.modules.vehicle;

import com.driveflow.common.ApiResponse;
import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Page;
import com.driveflow.modules.vehicle.VehicleData.AdminVehicle;
import com.driveflow.modules.vehicle.VehicleData.Input;
import com.driveflow.modules.vehicle.VehicleData.Patch;
import com.driveflow.modules.vehicle.VehicleData.Status;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static org.springframework.http.HttpStatus.*;

/** M02 车辆后台。状态历史只追加，占用的判断交给订单模块。 */
@RestController
@RequestMapping("/api/v1/admin/vehicles")
public class VehicleAdmin {
    private static final String SELECT = """
            SELECT v.id,plate_no,brand,model,category,seats,daily_price,status,
                   (SELECT GROUP_CONCAT(file_id ORDER BY position) FROM vehicle_image WHERE vehicle_id=v.id) AS images
            FROM vehicle v
            """;

    private final JdbcClient db;
    private final Availability availability;

    public VehicleAdmin(JdbcClient db, Availability availability) {
        this.db = db;
        this.availability = availability;
    }

    @GetMapping
    public ApiResponse<Page<AdminVehicle>> list(@RequestParam Map<String, String> params,
            @RequestParam(required = false) Status status,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        if (!Set.of("status", "page", "size").containsAll(params.keySet())) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_FILTER");
        }
        String filter = status == null ? null : status.name();
        var items = cars(db.sql(SELECT + """
                WHERE (:status IS NULL OR v.status=:status) ORDER BY v.id LIMIT :limit OFFSET :offset
                """).param("status", filter).param("limit", size).param("offset", (page - 1L) * size));
        long total = db.sql("SELECT COUNT(*) FROM vehicle v WHERE (:status IS NULL OR v.status=:status)")
                .param("status", filter).query(Long.class).single();
        return ApiResponse.ok(new Page<>(items, page, size, total));
    }

    @PostMapping
    @ResponseStatus(CREATED)
    @Transactional
    public ApiResponse<AdminVehicle> create(@Valid @RequestBody Input input) {
        String plate = plateNo(input.plateNo());
        requirePlateFree(plate, 0);
        long id;
        try {
            db.sql("""
                    INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
                    VALUES (?,?,?,?,?,?,?)
                    """).params(plate, text(input.brand()), text(input.model()), text(input.category()),
                    input.seats(), input.dailyPrice(), input.status().name()).update();
            id = db.sql("SELECT id FROM vehicle WHERE plate_no=?").param(plate).query(Long.class).single();
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(CONFLICT, "PLATE_TAKEN");
        }
        db.sql("INSERT INTO vehicle_status_history(vehicle_id,status,valid_from) VALUES (?,?,NOW(3))")
                .params(id, input.status().name()).update();
        replaceImages(id, input.imageIds());
        return ApiResponse.ok(require(id));
    }

    @PatchMapping("/{id}")
    @Transactional
    public ApiResponse<AdminVehicle> update(@PathVariable long id, @Valid @RequestBody Patch input) {
        if (input.empty()) throw new ResponseStatusException(BAD_REQUEST, "EMPTY_PATCH");
        Status current = db.sql("SELECT status FROM vehicle WHERE id=? FOR UPDATE")
                .param(id).query(String.class).optional()
                .map(Status::valueOf)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "VEHICLE_NOT_FOUND"));
        var sets = new ArrayList<String>();
        var args = new ArrayList<Object>();
        if (input.plateNo() != null) {
            String plate = plateNo(input.plateNo());
            requirePlateFree(plate, id);
            sets.add("plate_no=?");
            args.add(plate);
        }
        if (input.brand() != null) { sets.add("brand=?"); args.add(text(input.brand())); }
        if (input.model() != null) { sets.add("model=?"); args.add(text(input.model())); }
        if (input.category() != null) { sets.add("category=?"); args.add(text(input.category())); }
        if (input.seats() != null) { sets.add("seats=?"); args.add(input.seats()); }
        if (input.dailyPrice() != null) { sets.add("daily_price=?"); args.add(input.dailyPrice()); }
        Status next = input.status();
        boolean advancing = next != null && VehicleStatusRules.changed(current, next);
        if (advancing) {
            VehicleStatusRules.requireLeavable(current, next, hasActiveOrders(id));
            sets.add("status=?");
            args.add(next.name());
        }
        if (!sets.isEmpty()) {
            args.add(id);
            db.sql("UPDATE vehicle SET " + String.join(",", sets) + " WHERE id=?").params(args.toArray()).update();
        }
        if (advancing) {
            db.sql("""
                    UPDATE vehicle_status_history
                    SET valid_to=GREATEST(NOW(3),valid_from + INTERVAL 1000 MICROSECOND)
                    WHERE vehicle_id=? AND valid_to IS NULL
                    """).param(id).update();
            db.sql("INSERT INTO vehicle_status_history(vehicle_id,status,valid_from) VALUES (?,?,NOW(3))")
                    .params(id, next.name()).update();
        }
        if (input.imageIds() != null) replaceImages(id, input.imageIds());
        return ApiResponse.ok(require(id));
    }

    private List<AdminVehicle> cars(JdbcClient.StatementSpec query) {
        return query.query((rs, n) -> new AdminVehicle(rs.getString("id"), rs.getString("plate_no"),
                rs.getString("brand"), rs.getString("model"), rs.getString("category"), rs.getInt("seats"),
                rs.getString("daily_price"), rs.getString("status"),
                rs.getString("images") == null ? List.of() : List.of(rs.getString("images").split(",")))).list();
    }

    private AdminVehicle require(long id) {
        return cars(db.sql(SELECT + " WHERE v.id=?").param(id)).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "VEHICLE_NOT_FOUND"));
    }

    private boolean hasActiveOrders(long id) {
        return !availability.occupied(List.of(id), availability.today(), availability.today().plusDays(90)).isEmpty();
    }

    private void requirePlateFree(String plate, long self) {
        long taken = db.sql("SELECT COUNT(*) FROM vehicle WHERE plate_no=? AND id<>?")
                .params(plate, self).query(Long.class).single();
        if (taken > 0) throw new ResponseStatusException(CONFLICT, "PLATE_TAKEN");
    }

    private void replaceImages(long vehicleId, List<String> imageIds) {
        var files = new LinkedHashSet<Long>();
        for (String raw : imageIds) {
            if (!raw.trim().matches("[1-9][0-9]{0,17}")) throw new ResponseStatusException(BAD_REQUEST, "INVALID_IMAGE");
            if (!files.add(Long.valueOf(raw.trim()))) throw new ResponseStatusException(BAD_REQUEST, "INVALID_IMAGE");
        }
        if (!files.isEmpty()) {
            long found = db.sql("SELECT COUNT(*) FROM file_asset WHERE scope='VEHICLE' AND id IN (:ids)")
                    .param("ids", files).query(Long.class).single();
            if (found != files.size()) throw new ResponseStatusException(BAD_REQUEST, "INVALID_IMAGE");
        }
        db.sql("DELETE FROM vehicle_image WHERE vehicle_id=?").param(vehicleId).update();
        int position = 0;
        for (long fileId : files) {
            db.sql("INSERT INTO vehicle_image(vehicle_id,file_id,position) VALUES (?,?,?)")
                    .params(vehicleId, fileId, position++).update();
        }
    }

    private static String plateNo(String raw) {
        String value = raw.replaceAll("\\s", "").toUpperCase();
        if (value.isEmpty()) throw new ResponseStatusException(BAD_REQUEST, "INVALID_VEHICLE");
        return value;
    }

    private static String text(String raw) {
        String value = raw.trim();
        if (value.isEmpty()) throw new ResponseStatusException(BAD_REQUEST, "INVALID_VEHICLE");
        return value;
    }
}
