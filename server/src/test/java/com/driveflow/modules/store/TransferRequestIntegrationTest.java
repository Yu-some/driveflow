package com.driveflow.modules.store;

import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class TransferRequestIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired TransferRequestController transfers;
    @Autowired StoreController stores;
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;

    final String tag = "tf" + UUID.randomUUID().toString().substring(0, 8);
    final String plate = "P" + tag;
    final String model = tag + " Model";
    long requesterStore, sourceStore, car;
    UserView headquarters, requester, source;

    private UserView account(String suffix, Long storeId) {
        String name = tag + "-" + suffix;
        db.update("""
                INSERT INTO user_account(username,password_hash,nickname,role,status,store_id)
                VALUES (?,'!',?,'ADMIN','ACTIVE',?)
                """, name, name, storeId);
        long id = db.queryForObject("SELECT id FROM user_account WHERE username=?", Long.class, name);
        return new UserView(String.valueOf(id), name, name, null, "ADMIN", "ACTIVE", storeId);
    }

    private long store(String suffix) {
        String name = tag + "-" + suffix;
        db.update("INSERT INTO store(city,name,address,phone) VALUES (?,?,?,?)",
                "测试城市", name, "测试地址", "000-00000000");
        return db.queryForObject("SELECT id FROM store WHERE name=?", Long.class, name);
    }

    @BeforeEach
    void setup() {
        assertEquals("driveflow_test", db.queryForObject("SELECT DATABASE()", String.class));
        requesterStore = store("requesting");
        sourceStore = store("source");
        headquarters = account("hq", null);
        requester = account("requester", requesterStore);
        source = account("source", sourceStore);
        db.update("""
                INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id,
                  energy,gearbox,luggage_l)
                VALUES (?,?,?,?,?,?,'LISTED',?,?, 'PETROL','AUTO',500)
                """, plate, "测试品牌", model, "测试车型", 5, new BigDecimal("300.00"), sourceStore, sourceStore);
        car = db.queryForObject("SELECT id FROM vehicle WHERE plate_no=?", Long.class, plate);
        db.update("INSERT INTO vehicle_status_history(vehicle_id,status,valid_from) VALUES (?,'LISTED',NOW(3))", car);
    }

    @AfterEach
    void cleanup() {
        db.update("DELETE FROM admin_audit WHERE actor_id IN (?,?,?)",
                Long.valueOf(headquarters.id()), Long.valueOf(requester.id()), Long.valueOf(source.id()));
        db.update("DELETE FROM vehicle_transfer WHERE request_id IN (SELECT id FROM vehicle_transfer_request WHERE requesting_store_id IN (?,?))",
                requesterStore, sourceStore);
        db.update("DELETE FROM vehicle_transfer_request WHERE requesting_store_id IN (?,?)", requesterStore, sourceStore);
        db.update("DELETE FROM vehicle_status_history WHERE vehicle_id=?", car);
        db.update("DELETE FROM vehicle WHERE id=?", car);
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
        db.update("DELETE FROM store WHERE id IN (?,?)", requesterStore, sourceStore);
    }

    private LocalDateTime nextDay() {
        return LocalDateTime.now(ZoneId.of("Asia/Shanghai")).plusDays(1);
    }

    private long request(int quantity) {
        return transfers.create(requester, new TransferRequestController.CreateInput(
                model, quantity, nextDay(), "门店缺车，申请调入")).data().id();
    }

    @Test
    void branchRequestHqMatchSourceDispatchTargetArrivalAndInbound() {
        long requestId = request(1);
        assertFalse(transfers.board(source).data().requests().stream().anyMatch(r -> r.id() == requestId));

        var candidates = transfers.candidates(headquarters, requestId).data();
        assertTrue(candidates.stream().anyMatch(c -> c.vehicleId() == car && c.currentStoreId() == sourceStore));

        var forbidden = assertThrows(ResponseStatusException.class, () -> transfers.decide(
                requester, requestId, new TransferRequestController.Decision(true, List.of(car), null)));
        assertEquals(403, forbidden.getStatusCode().value());

        var wrongCount = assertThrows(ResponseStatusException.class, () -> transfers.decide(
                headquarters, requestId, new TransferRequestController.Decision(true, List.of(), null)));
        assertEquals("INVALID_VEHICLE_COUNT", wrongCount.getReason());

        var approved = transfers.decide(headquarters, requestId,
                new TransferRequestController.Decision(true, List.of(car), null)).data();
        assertEquals("APPROVED", approved.status());
        assertEquals(1, approved.items().size());
        var item = approved.items().get(0);
        assertEquals("MATCHED", item.status());
        assertEquals(sourceStore, item.fromStoreId());
        assertEquals(requesterStore, item.toStoreId());
        assertEquals(car, item.vehicleId());
        assertEquals("PENDING_INBOUND", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        assertEquals(sourceStore, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car));
        assertTrue(transfers.board(source).data().requests().stream().anyMatch(r -> r.id() == requestId));

        var legacy = assertThrows(ResponseStatusException.class,
                () -> stores.submit(source, new StoreController.Move(car, requesterStore)));
        assertEquals("TRANSFER_CONFLICT", legacy.getReason());

        var hqDispatch = assertThrows(ResponseStatusException.class,
                () -> transfers.dispatch(headquarters, requestId, item.id()));
        assertEquals(403, hqDispatch.getStatusCode().value());
        var targetDispatch = assertThrows(ResponseStatusException.class,
                () -> transfers.dispatch(requester, requestId, item.id()));
        assertEquals(403, targetDispatch.getStatusCode().value());

        var dispatched = transfers.dispatch(source, requestId, item.id()).data();
        assertEquals("APPROVED", dispatched.status());
        assertEquals("DISPATCHED", dispatched.items().get(0).status());
        assertEquals("PENDING_INBOUND", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        assertEquals(sourceStore, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car));

        // 尚未确认到店时不能直接检查入库，确认到店与检查入库必须是两个独立动作。
        var earlyInbound = assertThrows(ResponseStatusException.class,
                () -> transfers.inbound(requester, requestId, item.id(),
                        new TransferRequestController.InboundInput("LISTED", "提前入库")));
        assertEquals("INVALID_STATE", earlyInbound.getReason());

        var sourceReceive = assertThrows(ResponseStatusException.class,
                () -> transfers.receive(source, requestId, item.id()));
        assertEquals(403, sourceReceive.getStatusCode().value());

        var arrived = transfers.receive(requester, requestId, item.id()).data();
        assertEquals("APPROVED", arrived.status());
        assertEquals("ARRIVED", arrived.items().get(0).status());
        assertEquals(Long.valueOf(requester.id()), arrived.items().get(0).arrivedBy());
        assertNotNull(arrived.items().get(0).arrivedAt());
        assertNull(arrived.items().get(0).receivedBy());
        assertNull(arrived.items().get(0).receivedAt());
        assertNull(arrived.items().get(0).movedAt());
        assertNull(arrived.items().get(0).inboundStatus());
        assertEquals("PENDING_INBOUND", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        assertEquals(sourceStore, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car));
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM vehicle_transfer WHERE id=? AND status='ARRIVED' AND arrived_by=? AND arrived_at IS NOT NULL
                """, Integer.class, item.id(), Long.valueOf(requester.id())));

        var againArrive = assertThrows(ResponseStatusException.class,
                () -> transfers.receive(requester, requestId, item.id()));
        assertEquals("INVALID_STATE", againArrive.getReason());

        var sourceInbound = assertThrows(ResponseStatusException.class,
                () -> transfers.inbound(source, requestId, item.id(),
                        new TransferRequestController.InboundInput("LISTED", "越权入库")));
        assertEquals(403, sourceInbound.getStatusCode().value());

        var received = transfers.inbound(requester, requestId, item.id(),
                new TransferRequestController.InboundInput("LISTED", "外观、随车物品检查正常")).data();
        assertEquals("COMPLETED", received.status());
        assertEquals("COMPLETED", received.items().get(0).status());
        assertEquals("LISTED", received.items().get(0).inboundStatus());
        assertEquals("外观、随车物品检查正常", received.items().get(0).inspectionNote());
        assertEquals(Long.valueOf(requester.id()), received.items().get(0).receivedBy());
        assertNotNull(received.items().get(0).receivedAt());
        assertNotNull(received.items().get(0).movedAt());
        assertNotNull(received.items().get(0).arrivedAt());
        assertEquals("LISTED", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        assertEquals(requesterStore, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car));
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM vehicle_status_history WHERE vehicle_id=? AND status='PENDING_INBOUND' AND valid_to IS NOT NULL
                """, Integer.class, car));
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM vehicle_status_history WHERE vehicle_id=? AND status='LISTED' AND valid_to IS NULL
                """, Integer.class, car));

        var again = assertThrows(ResponseStatusException.class,
                () -> transfers.inbound(requester, requestId, item.id(),
                        new TransferRequestController.InboundInput("LISTED", "重复")));
        assertEquals("INVALID_STATE", again.getReason());
    }

    @Test
    void inboundInspectionRecordsChosenVehicleStatus() {
        long requestId = request(1);
        var approved = transfers.decide(headquarters, requestId,
                new TransferRequestController.Decision(true, List.of(car), null)).data();
        var item = approved.items().get(0);
        transfers.dispatch(source, requestId, item.id());
        var arrived = transfers.receive(requester, requestId, item.id()).data();
        assertEquals("ARRIVED", arrived.items().get(0).status());
        assertEquals("APPROVED", arrived.status());
        assertEquals("PENDING_INBOUND", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        assertEquals(sourceStore, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car));

        var invalid = assertThrows(ResponseStatusException.class, () -> transfers.inbound(
                requester, requestId, item.id(), new TransferRequestController.InboundInput("PENDING_INBOUND", "非法状态")));
        assertEquals("INVALID_INBOUND_STATUS", invalid.getReason());
        assertEquals("PENDING_INBOUND", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        assertEquals("ARRIVED", db.queryForObject("SELECT status FROM vehicle_transfer WHERE id=?", String.class, item.id()));
        assertEquals(sourceStore, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car));

        var received = transfers.inbound(requester, requestId, item.id(),
                new TransferRequestController.InboundInput("MAINTENANCE", "右后门划痕，转维保")).data();
        assertEquals("COMPLETED", received.status());
        assertEquals("COMPLETED", received.items().get(0).status());
        assertEquals("MAINTENANCE", received.items().get(0).inboundStatus());
        assertEquals("右后门划痕，转维保", received.items().get(0).inspectionNote());
        assertEquals("MAINTENANCE", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        assertEquals(requesterStore, db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?", Long.class, car));
        assertEquals(1, db.queryForObject("""
                SELECT COUNT(*) FROM vehicle_status_history WHERE vehicle_id=? AND status='MAINTENANCE' AND valid_to IS NULL
                """, Integer.class, car));
        assertEquals("MAINTENANCE", db.queryForObject(
                "SELECT inbound_status FROM vehicle_transfer WHERE id=?", String.class, item.id()));
    }

    @Test
    void headquartersRejectsPendingRequestAndCannotCreateAsHeadquarters() {
        long requestId = request(1);
        var missingReason = assertThrows(ResponseStatusException.class, () -> transfers.decide(
                headquarters, requestId, new TransferRequestController.Decision(false, null, " ")));
        assertEquals("REJECT_REASON_REQUIRED", missingReason.getReason());
        var rejected = transfers.decide(headquarters, requestId,
                new TransferRequestController.Decision(false, null, "库存不足")).data();
        assertEquals("REJECTED", rejected.status());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM vehicle_transfer WHERE request_id=?",
                Integer.class, requestId));
        assertEquals("LISTED", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, car));
        var hqCreate = assertThrows(ResponseStatusException.class, () -> transfers.create(headquarters,
                new TransferRequestController.CreateInput(model, 1, nextDay(), "总部不能代发")));
        assertEquals(403, hqCreate.getStatusCode().value());
    }

    @Test
    void branchCanCreateThroughSecuredHttpEndpoint() throws Exception {
        var body = json.writeValueAsString(new TransferRequestController.CreateInput(
                model, 1, nextDay(), "HTTP 门店申请"));
        MvcResult result = http.perform(post("/api/v1/admin/transfer-requests")
                        .with(authentication(UsernamePasswordAuthenticationToken.authenticated(requester, null,
                                List.of(new SimpleGrantedAuthority("ROLE_BRANCH")))))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn();
        long id = json.readTree(result.getResponse().getContentAsByteArray()).at("/data/id").asLong();
        assertTrue(id > 0);
        assertEquals("PENDING", db.queryForObject("SELECT status FROM vehicle_transfer_request WHERE id=?",
                String.class, id));
    }
}
