package com.driveflow.modules.statistics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.time.Clock;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;

@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
class StoreBoardIntegrationTest {
    @Test
    void countsBookingsByPickupStoreAndBeijingDayWithoutInflatingReceipts() {
        String url = "jdbc:mysql://" + System.getenv().getOrDefault("DB_HOST", "127.0.0.1") + ":"
                + System.getenv().getOrDefault("DB_PORT", "3306") + "/driveflow_test";
        try (var connection = new SingleConnectionDataSource(url,
                System.getenv().getOrDefault("DB_USER", "driveflow"), System.getenv("DB_PASSWORD"), true)) {
            var db = JdbcClient.create(connection);
            db.sql("CREATE TEMPORARY TABLE store(id BIGINT, name VARCHAR(20), city VARCHAR(20))").update();
            db.sql("CREATE TEMPORARY TABLE rental_order(id BIGINT, pickup_store_id BIGINT, return_store_id BIGINT, status VARCHAR(20), created_at DATETIME)").update();
            db.sql("CREATE TEMPORARY TABLE settlement(order_id BIGINT, paid_amount DECIMAL(12,2), paid_at DATETIME)").update();
            db.sql("INSERT INTO store VALUES (1,'A','X'), (2,'B','X'), (3,'C','Y')").update();
            db.sql("""
                    INSERT INTO rental_order VALUES
                    (1,1,2,'PENDING','2026-12-29 16:00:00'), (2,1,2,'APPROVED','2026-12-30 15:59:59'),
                    (3,2,1,'REJECTED','2026-12-30 10:00:00'), (4,2,1,'CANCELLED','2026-12-30 12:00:00'),
                    (5,1,2,'PENDING','2026-12-30 16:00:00'), (6,1,2,'SETTLED','2026-12-29 15:59:59')
                    """).update();
            db.sql("INSERT INTO settlement VALUES (6,125.50,'2026-12-30 05:00:00')").update();
            var service = new StatisticsService(db, Clock.systemUTC());
            var day = LocalDate.of(2026, 12, 30);
            var all = service.storeBoard(day, day, null);
            assertEquals(new StatisticsService.Bookings(4, 1, 1, 1, 1), all.bookings());
            assertEquals("125.50", all.revenueTotal());
            assertEquals("125.50", all.branches().get(1).revenue());
            assertEquals(StatisticsService.Bookings.EMPTY, all.branches().get(2).bookings());
            var branch = service.storeBoard(day, day, 1L);
            assertEquals(1, branch.branches().size());
            assertEquals(new StatisticsService.Bookings(2, 1, 1, 0, 0), branch.bookings());
            assertEquals("0.00", branch.revenueTotal());
        }
    }
}
