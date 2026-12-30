package com.driveflow.modules.vehicle;

import com.driveflow.modules.order.Availability;
import com.driveflow.modules.order.OrderData.Dates;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.user.entity.Account.UserView;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
@SpringBootTest(properties = {"DB_NAME=driveflow_test", "driveflow.demo-enabled=false"})
@AutoConfigureMockMvc
class VehicleAdminTest {
    @Autowired JdbcTemplate db;
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired OrderService orders;
    @Autowired Availability availability;

    final String tag = UUID.randomUUID().toString().substring(0, 12);
    UserView admin, driver;

    private UserView account(String role, String suffix) {
        String name = tag + suffix;
        db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,'!',?,?,'ACTIVE')",
                name, name, role);
        return new UserView(db.queryForObject("SELECT id FROM user_account WHERE username=?", String.class, name),
                name, name, role, "ACTIVE");
    }

    @BeforeEach
    void setup() {
        assertEquals("driveflow_test", db.queryForObject("SELECT DATABASE()", String.class));
        admin = account("ADMIN", "admin");
        driver = account("USER", "driver");
    }

    @AfterEach
    void cleanup() {
        if (admin == null) return;
        String plates = tag + "%";
        db.update("DELETE FROM rental_order WHERE vehicle_id IN (SELECT id FROM vehicle WHERE plate_no LIKE ?)", plates);
        db.update("DELETE FROM vehicle_image WHERE vehicle_id IN (SELECT id FROM vehicle WHERE plate_no LIKE ?)", plates);
        db.update("DELETE FROM vehicle_status_history WHERE vehicle_id IN (SELECT id FROM vehicle WHERE plate_no LIKE ?)", plates);
        db.update("DELETE FROM vehicle WHERE plate_no LIKE ?", plates);
        db.update("DELETE FROM file_asset WHERE uploader_id=?", Long.valueOf(admin.id()));
        db.update("DELETE FROM protection_plan_version WHERE publisher_id=?", Long.valueOf(admin.id()));
        db.update("DELETE FROM pricing_version WHERE publisher_id=?", Long.valueOf(admin.id()));
        db.update("DELETE FROM user_account WHERE username LIKE ?", tag + "%");
    }

    private org.springframework.test.web.servlet.request.RequestPostProcessor as(UserView actor) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + actor.role()))));
    }

    private long listed(String price) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plateNo", tag);
        body.put("brand", "远山");
        body.put("model", "青屿 S7");
        body.put("category", "SUV");
        body.put("seats", 5);
        body.put("dailyPrice", price);
        body.put("status", "LISTED");
        body.put("imageIds", List.of());
        var response = http.perform(post("/api/v1/admin/vehicles").with(as(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(body)))
                .andExpect(status().isCreated()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).at("/data/id").asLong();
    }

    @Test
    void adminMaintainsVehicleWhileCatalogHidesPlate() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plateNo", " " + tag.toLowerCase() + " ");
        body.put("brand", "远山");
        body.put("model", "青屿 S7");
        body.put("category", "SUV");
        body.put("seats", 5);
        body.put("dailyPrice", "300.00");
        body.put("status", "LISTED");
        body.put("imageIds", List.of());
        var created = http.perform(post("/api/v1/admin/vehicles").with(as(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(body)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.plateNo").value(tag.toUpperCase()))
                .andExpect(jsonPath("$.data.dailyPrice").value("300.00"))
                .andReturn().getResponse();
        long id = json.readTree(created.getContentAsByteArray()).at("/data/id").asLong();

        http.perform(get("/api/v1/admin/vehicles?status=LISTED&size=100").with(as(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.id=='" + id + "')].plateNo")
                        .value(org.hamcrest.Matchers.hasItem(tag.toUpperCase())));
        http.perform(get("/api/v1/admin/vehicles?sort=id").with(as(admin)))
                .andExpect(status().isBadRequest());

        http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                        .content("{\"dailyPrice\":\"350.00\",\"seats\":7}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dailyPrice").value("350.00"))
                .andExpect(jsonPath("$.data.seats").value(7));
        http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                        .content("{}"))
                .andExpect(status().isBadRequest());
        http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                        .content("{\"seats\":12}"))
                .andExpect(status().isBadRequest());

        http.perform(get("/api/v1/vehicles/" + id).with(as(driver)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.plateNo").doesNotExist())
                .andExpect(jsonPath("$.data.dailyPrice").value("350.00"));
        http.perform(get("/api/v1/admin/vehicles").with(as(driver))).andExpect(status().isForbidden());
    }

    @Test
    void duplicatePlateIsRejected() throws Exception {        listed("300.00");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plateNo", tag);
        body.put("brand", "逐光");
        body.put("model", "逐光 E5");
        body.put("category", "舒适型");
        body.put("seats", 5);
        body.put("dailyPrice", "230.00");
        body.put("status", "LISTED");
        body.put("imageIds", List.of());
        http.perform(post("/api/v1/admin/vehicles").with(as(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(body)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PLATE_TAKEN"));
    }

    @Test
    void nonPositiveDailyPriceIsRejected() throws Exception {
        for (String price : List.of("0", "-1.00", "0.001")) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("plateNo", tag + "p");
            body.put("brand", "远山");
            body.put("model", "青屿 S7");
            body.put("category", "SUV");
            body.put("seats", 5);
            body.put("dailyPrice", price);
            body.put("status", "LISTED");
            body.put("imageIds", List.of());
            http.perform(post("/api/v1/admin/vehicles").with(as(admin))
                            .contentType("application/json").content(json.writeValueAsBytes(body)))
                    .andExpect(status().isBadRequest());
        }
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM vehicle WHERE plate_no=?", Integer.class, tag + "p"));

        long id = listed("300.00");
        for (String price : List.of("0", "-50.00")) {
            http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                            .content("{\"dailyPrice\":\"" + price + "\"}"))
                    .andExpect(status().isBadRequest());
        }
        assertEquals("300.00", db.queryForObject("SELECT daily_price FROM vehicle WHERE id=?", String.class, id));
    }

    @ParameterizedTest
    @CsvSource({"1,PENDING,OFFLINE", "90,PENDING,OFFLINE", "100,APPROVED,MAINTENANCE", "-7,RENTING,OFFLINE"})
    void statusHistoryAdvancesAndBusyVehicleCannotLeaveListing(int leadDays, String state, String target) throws Exception {
        long id = listed("300.00");
        http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                        .content("{\"status\":\"MAINTENANCE\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("MAINTENANCE"));
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM vehicle_status_history WHERE vehicle_id=? AND valid_to IS NULL", Integer.class, id));
        assertEquals(2, db.queryForObject(
                "SELECT COUNT(*) FROM vehicle_status_history WHERE vehicle_id=?", Integer.class, id));

        http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                        .content("{\"status\":\"LISTED\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("LISTED"));

        db.update("""
                INSERT INTO pricing_version(version_no,weekend_rate,tiers,publisher_id)
                SELECT COALESCE(MAX(version_no),0)+1,1.2,'[{"minDays":7,"rate":0.90}]',? FROM pricing_version
                """, Long.valueOf(admin.id()));
        long pricing = db.queryForObject("SELECT MAX(id) FROM pricing_version", Long.class);
        var start = availability.today().plusDays(leadDays);
        db.update("""
                INSERT INTO rental_order(order_no,user_id,vehicle_id,pricing_id,start_date,end_date,status,
                  vehicle_snapshot,quote_snapshot,rent_amount) VALUES (?,?,?,?,?,?,?,'{}','{}',1998.00)
                """, "T" + tag, Long.valueOf(driver.id()), id, pricing, start, start.plusDays(7), state);

        http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("status", target))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VEHICLE_BUSY"));
        assertEquals("LISTED", db.queryForObject("SELECT status FROM vehicle WHERE id=?", String.class, id));
        assertEquals(1, db.queryForObject(
                "SELECT COUNT(*) FROM vehicle_status_history WHERE vehicle_id=? AND valid_to IS NULL", Integer.class, id));

        db.update("DELETE FROM rental_order WHERE vehicle_id=?", id);
        http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                        .content("{\"status\":\"OFFLINE\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("OFFLINE"));
    }

    @Test
    void imagesAreBoundInGivenOrderAndMustExist() throws Exception {
        long id = listed("300.00");
        for (String key : List.of(tag + "-a", tag + "-b")) {
            db.update("""
                    INSERT INTO file_asset(uploader_id,storage_key,mime_type,byte_size,scope)
                    VALUES (?,?,'image/jpeg',1024,'VEHICLE')
                    """, Long.valueOf(admin.id()), key);
        }
        long first = db.queryForObject("SELECT id FROM file_asset WHERE storage_key=?", Long.class, tag + "-a");
        long second = db.queryForObject("SELECT id FROM file_asset WHERE storage_key=?", Long.class, tag + "-b");

        http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                        .content("{\"imageIds\":[\"" + second + "\",\"" + first + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.imageIds[0]").value(String.valueOf(second)))
                .andExpect(jsonPath("$.data.imageIds[1]").value(String.valueOf(first)));
        assertEquals(0, db.queryForObject(
                "SELECT position FROM vehicle_image WHERE vehicle_id=? AND file_id=?", Integer.class, id, second));

        http.perform(patch("/api/v1/admin/vehicles/" + id).with(as(admin)).contentType("application/json")
                        .content("{\"imageIds\":[\"999999999\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_IMAGE"));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM vehicle_image WHERE vehicle_id=?", Integer.class, id));
    }

    @Test
    void publishedRuleAppliesToNewQuotesOnly() throws Exception {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("weekendRate", 1.2);
        rule.put("tiers", List.of(Map.of("minDays", 7, "rate", 0.90)));
        var published = http.perform(put("/api/v1/admin/pricing-rules").with(as(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(rule)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tiers[0].minDays").value(7))
                .andExpect(jsonPath("$.data.tiers[0].rate").value(0.90))
                .andReturn().getResponse();
        int version = json.readTree(published.getContentAsByteArray()).at("/data/versionNo").asInt();
        http.perform(get("/api/v1/admin/pricing-rules").with(as(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.versionNo").value(version));
        http.perform(get("/api/v1/admin/pricing-rules/versions").with(as(admin)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].versionNo").value(version))
                .andExpect(jsonPath("$.data[0].tiers[0].minDays").value(7));
        http.perform(get("/api/v1/admin/pricing-rules/versions").with(as(driver))).andExpect(status().isForbidden());
        http.perform(put("/api/v1/admin/pricing-rules").with(as(driver))
                        .contentType("application/json").content(json.writeValueAsBytes(rule)))
                .andExpect(status().isForbidden());

        long car = listed("300.00");
        LocalDate start = availability.today().with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        var dates = new Dates(String.valueOf(car), start, start.plusDays(7));
        var quote = orders.quote(dates);
        assertEquals("2220.00", quote.subtotal());
        assertEquals("222.00", quote.discount());
        assertEquals("1998.00", quote.total());
        assertEquals(String.valueOf(version), quote.ruleVersion());

        http.perform(patch("/api/v1/admin/vehicles/" + car).with(as(admin)).contentType("application/json")
                        .content("{\"dailyPrice\":\"350.00\"}"))
                .andExpect(status().isOk());
        var repriced = orders.quote(dates);
        assertEquals("2331.00", repriced.total());
        assertNotEquals(quote.quoteFingerprint(), repriced.quoteFingerprint());
        assertEquals(quote.ruleVersion(), repriced.ruleVersion());
    }

    private long listedWith(String energy, String gearbox, int luggageL, String model) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plateNo", tag + UUID.randomUUID().toString().substring(0, 4));
        body.put("brand", "远山");
        body.put("model", model);
        body.put("category", "SUV");
        body.put("seats", 5);
        body.put("dailyPrice", "300.00");
        body.put("status", "LISTED");
        body.put("imageIds", List.of());
        body.put("energy", energy);
        body.put("gearbox", gearbox);
        body.put("luggageL", luggageL);
        var response = http.perform(post("/api/v1/admin/vehicles").with(as(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(body)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.energy").value(energy))
                .andExpect(jsonPath("$.data.gearbox").value(gearbox))
                .andExpect(jsonPath("$.data.luggageL").value(luggageL))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).at("/data/id").asLong();
    }

    private void publishRule() throws Exception {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("weekendRate", 1.2);
        rule.put("tiers", List.of(Map.of("minDays", 7, "rate", 0.90)));
        rule.put("hourRate", 20);
        rule.put("overdueHourRate", 20);
        rule.put("graceMinutes", 30);
        rule.put("prepMinutes", 30);
        rule.put("prepFee", 20);
        http.perform(put("/api/v1/admin/pricing-rules").with(as(admin)).contentType("application/json")
                        .content(json.writeValueAsBytes(rule)))
                .andExpect(status().isOk());
    }

    private long publishBasicPlan(String fee) throws Exception {
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("code", "BASIC");
        plan.put("name", "基础保障");
        plan.put("dailyFee", new java.math.BigDecimal(fee));
        plan.put("deductible", new java.math.BigDecimal("2000.00"));
        plan.put("terms", "车损免赔 2,000 元，不含轮胎与内饰");
        var response = http.perform(post("/api/v1/admin/protection-plans").with(as(admin))
                        .contentType("application/json").content(json.writeValueAsBytes(plan)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).at("/data/id").asLong();
    }

    @Test
    void catalogFiltersEnergyAndLuggageWithTripTotal() throws Exception {
        publishRule();
        String model = "问界 M5 " + tag;
        long first = listedWith("EV", "AUTO", 520, model);
        long second = listedWith("EV", "AUTO", 520, model);
        long petrol = listedWith("PETROL", "MANUAL", 300, model);

        LocalDate start = availability.today().plusDays(1);
        OffsetDateTime startAt = start.atTime(10, 0).atOffset(ZoneOffset.ofHours(8));
        OffsetDateTime endAt = start.plusDays(2).atTime(10, 0).atOffset(ZoneOffset.ofHours(8));
        http.perform(get("/api/v1/vehicles").with(as(driver))
                        .param("startAt", startAt.toString()).param("endAt", endAt.toString())
                        .param("pickupStoreId", "1").param("size", "100")
                        .param("energy", "EV").param("minLuggage", "500"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.id=='" + first + "')].energy").value(
                        org.hamcrest.Matchers.hasItem("EV")))
                .andExpect(jsonPath("$.data.items[?(@.id=='" + first + "')].totalPrice").isNotEmpty())
                .andExpect(jsonPath("$.data.items[?(@.id=='" + first + "')].sameModelCount").value(
                        org.hamcrest.Matchers.hasItem(2)))
                .andExpect(jsonPath("$.data.items[?(@.id=='" + petrol + "')]").isEmpty());

        db.update("UPDATE vehicle SET daily_price=200 WHERE id=?", second);
        for (int page = 1; page <= 2; page++) {
            http.perform(get("/api/v1/vehicles").with(as(driver))
                            .param("model", model).param("energy", "EV").param("pickupStoreId", "1")
                            .param("startAt", startAt.toString()).param("endAt", endAt.toString())
                            .param("sort", "TOTAL_ASC").param("size", "1").param("page", Integer.toString(page)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(2))
                    .andExpect(jsonPath("$.data.items.length()").value(1))
                    .andExpect(jsonPath("$.data.items[0].id").value(String.valueOf(page == 1 ? second : first)));
        }
        http.perform(get("/api/v1/vehicles?energy=STEAM").with(as(driver))).andExpect(status().isBadRequest());
        http.perform(get("/api/v1/vehicles?minSeats=10").with(as(driver))).andExpect(status().isBadRequest());
        http.perform(get("/api/v1/vehicles?minLuggage=2001").with(as(driver))).andExpect(status().isBadRequest());
    }

    @Test
    void protectionPlanAddsDailyFeeAndStopsForNewQuotes() throws Exception {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("weekendRate", 1.2);
        rule.put("tiers", List.of(Map.of("minDays", 7, "rate", 0.90), Map.of("minDays", 3, "rate", 0.95)));
        rule.put("hourRate", 20);
        rule.put("overdueHourRate", 20);
        rule.put("graceMinutes", 30);
        rule.put("prepMinutes", 30);
        rule.put("prepFee", 20);
        http.perform(put("/api/v1/admin/pricing-rules").with(as(admin)).contentType("application/json")
                        .content(json.writeValueAsBytes(rule)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.graceMinutes").value(30));

        long car = listed("300.00");
        long plan = publishBasicPlan("30.00");
        LocalDate start = availability.today().with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));

        Map<String, Object> dates = new LinkedHashMap<>();
        dates.put("vehicleId", String.valueOf(car));
        dates.put("startAt", start.atTime(10, 0).atOffset(ZoneOffset.ofHours(8)).toString());
        dates.put("endAt", start.plusDays(7).atTime(10, 0).atOffset(ZoneOffset.ofHours(8)).toString());
        String plain = http.perform(post("/api/v1/quotes").with(as(driver)).contentType("application/json")
                        .content(json.writeValueAsBytes(dates)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("2018.00"))
                .andReturn().getResponse().getContentAsString();

        dates.put("protectionPlanId", plan);
        String insured = http.perform(post("/api/v1/pricing/quotes").with(as(driver)).contentType("application/json")
                        .content(json.writeValueAsBytes(dates)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value("2228.00"))
                .andExpect(jsonPath("$.data.payable").value("2228.00"))
                .andExpect(jsonPath("$.data.protectionPlan").value("基础保障"))
                .andExpect(jsonPath("$.data.items[?(@.code=='PROTECTION')].amount")
                        .value(org.hamcrest.Matchers.hasItem("210.00")))
                .andReturn().getResponse().getContentAsString();
        assertNotEquals(json.readTree(plain).at("/data/quoteFingerprint").asText(),
                json.readTree(insured).at("/data/quoteFingerprint").asText());

        http.perform(post("/api/v1/admin/protection-plans/" + plan + "/retire").with(as(admin)))
                .andExpect(status().isOk());
        http.perform(post("/api/v1/pricing/quotes").with(as(driver)).contentType("application/json")
                        .content(json.writeValueAsBytes(dates)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PROTECTION_PLAN"));

        http.perform(post("/api/v1/admin/protection-plans").with(as(driver)).contentType("application/json")
                        .content("{\"code\":\"BASIC\",\"name\":\"基础保障\",\"dailyFee\":30,\"deductible\":2000,\"terms\":\"示例\"}"))
                .andExpect(status().isForbidden());
    }
}
