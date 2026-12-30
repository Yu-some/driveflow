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
import com.driveflow.modules.user.entity.Account.UserView;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import static org.springframework.http.HttpStatus.*;

/** M02 车辆后台。状态历史只追加，占用的判断交给订单模块。 */
@RestController
@RequestMapping("/api/v1/admin/vehicles")
public class VehicleAdmin {
    private static final String SELECT = """
            SELECT v.id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id,
                   energy,gearbox,luggage_l,
                   (SELECT GROUP_CONCAT(file_id ORDER BY position) FROM vehicle_image WHERE vehicle_id=v.id) AS images
            FROM vehicle v
            """;

    private final JdbcClient db;
    private final Availability availability;
    private final VehicleLifecycle lifecycle;

    public VehicleAdmin(JdbcClient db, Availability availability, VehicleLifecycle lifecycle) {
        this.db = db;
        this.availability = availability;
        this.lifecycle = lifecycle;
    }

    @GetMapping
    public ApiResponse<Page<AdminVehicle>> list(@AuthenticationPrincipal UserView actor, @RequestParam Map<String, String> params,
            @RequestParam(required = false) Status status,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        if (!Set.of("status", "page", "size").containsAll(params.keySet())) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_FILTER");
        }
        String filter = status == null ? null : status.name();
        var items = cars(db.sql(SELECT + """
                WHERE (:branch IS NULL OR current_store_id=:branch) AND (:status IS NULL OR v.status=:status) ORDER BY v.id LIMIT :limit OFFSET :offset
                """).param("branch", actor.storeId()).param("status", filter).param("limit", size).param("offset", (page - 1L) * size));
        long total = db.sql("SELECT COUNT(*) FROM vehicle v WHERE (:branch IS NULL OR current_store_id=:branch) AND (:status IS NULL OR v.status=:status)")
                .param("branch", actor.storeId()).param("status", filter).query(Long.class).single();
        return ApiResponse.ok(new Page<>(items, page, size, total));
    }

    @PostMapping
    @ResponseStatus(CREATED)
    @Transactional
    public ApiResponse<AdminVehicle> create(@AuthenticationPrincipal UserView actor, @Valid @RequestBody Input input) {
        if (isTransferStatus(input.status()))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_STATUS");
        long location = input.storeId() != null ? input.storeId() : actor.storeId() == null ? 1L : actor.storeId();
        actor.requireStore(location);
        if (db.sql("SELECT id FROM store WHERE id=?").param(location).query(Long.class).optional().isEmpty())
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_STORE");
        String plate = plateNo(input.plateNo());
        requirePlateFree(plate, 0);
        long id;
        try {
            db.sql("""
                    INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id,
                      energy,gearbox,luggage_l)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """).params(plate, text(input.brand()), text(input.model()), text(input.category()),
                    input.seats(), input.dailyPrice(), input.status().name(), location, location,
                    input.energyOrDefault().name(), input.gearboxOrDefault().name(), input.luggageOrDefault()).update();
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
    public ApiResponse<AdminVehicle> update(@AuthenticationPrincipal UserView actor, @PathVariable long id, @Valid @RequestBody Patch input) {
        if (input.empty()) throw new ResponseStatusException(BAD_REQUEST, "EMPTY_PATCH");
        Status current = db.sql("SELECT status FROM vehicle WHERE id=? FOR UPDATE")
                .param(id).query(String.class).optional()
                .map(Status::valueOf)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "VEHICLE_NOT_FOUND"));
        if (isTransferStatus(input.status()))
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_STATUS");
        if (isTransferStatus(current) && input.status() != null)
            throw new ResponseStatusException(CONFLICT, "VEHICLE_IN_TRANSFER");
        actor.requireStore(require(id).currentStoreId());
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
        if (input.energy() != null) { sets.add("energy=?"); args.add(input.energy().name()); }
        if (input.gearbox() != null) { sets.add("gearbox=?"); args.add(input.gearbox().name()); }
        if (input.luggageL() != null) { sets.add("luggage_l=?"); args.add(input.luggageL()); }
        Status next = input.status();
        boolean advancing = next != null && VehicleStatusRules.changed(current, next);
        if (advancing) VehicleStatusRules.requireLeavable(current, next, availability.hasActiveOrders(id));
        if (!sets.isEmpty()) {
            args.add(id);
            db.sql("UPDATE vehicle SET " + String.join(",", sets) + " WHERE id=?").params(args.toArray()).update();
        }
        if (advancing) lifecycle.changeStatus(id, next);
        if (input.imageIds() != null) replaceImages(id, input.imageIds());
        return ApiResponse.ok(require(id));
    }

    private List<AdminVehicle> cars(JdbcClient.StatementSpec query) {
        return query.query((rs, n) -> new AdminVehicle(rs.getString("id"), rs.getString("plate_no"),
                rs.getString("brand"), rs.getString("model"), rs.getString("category"), rs.getInt("seats"),
                rs.getString("daily_price"), rs.getString("status"), rs.getLong("home_store_id"), rs.getLong("current_store_id"),
                rs.getString("energy"), rs.getString("gearbox"), rs.getInt("luggage_l"),
                rs.getString("images") == null ? List.of() : List.of(rs.getString("images").split(",")))).list();
    }

    private AdminVehicle require(long id) {
        return cars(db.sql(SELECT + " WHERE v.id=?").param(id)).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "VEHICLE_NOT_FOUND"));
    }

    private void requirePlateFree(String plate, long self) {
        long taken = db.sql("SELECT COUNT(*) FROM vehicle WHERE plate_no=? AND id<>?")
                .params(plate, self).query(Long.class).single();
        if (taken > 0) throw new ResponseStatusException(CONFLICT, "PLATE_TAKEN");
    }

    private static boolean isTransferStatus(Status status) {
        return status == Status.TRANSFER || status == Status.PENDING_INBOUND;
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
