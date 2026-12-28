package com.driveflow.config;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "driveflow.demo-enabled", havingValue = "true")
public class DevelopmentData implements ApplicationRunner {
    private final JdbcTemplate db;
    private final PasswordEncoder encoder;
    private final Environment env;

    public DevelopmentData(JdbcTemplate db, PasswordEncoder encoder, Environment env) {
        this.db = db;
        this.encoder = encoder;
        this.env = env;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        account("driver", "林舟", "USER");
        account("admin", "总部管理员", "ADMIN");
        stores();
        db.update("""
                INSERT INTO pricing_version (version_no, weekend_rate, tiers, publisher_id)
                SELECT 1, 1.20, '[{"minDays":3,"rate":0.95},{"minDays":7,"rate":0.90},{"minDays":30,"rate":0.80}]', id
                FROM user_account WHERE username='admin' AND role='ADMIN'
                AND NOT EXISTS (SELECT 1 FROM pricing_version)
                """);
        vehicle(101, "远山", "青屿 S7", "SUV", 5, "LISTED", 300);
        vehicle(102, "远山", "远川 X9", "SUV", 7, "MAINTENANCE", 420);
        vehicle(103, "逐光", "逐光 E5", "舒适型", 5, "LISTED", 230);
        vehicle(104, "远山", "远川 X9", "SUV", 7, "LISTED", 420);
        vehicle(105, "逐光", "白沙 03", "经济型", 5, "LISTED", 180);
        vehicle(106, "微澜", "微澜 GT", "新能源", 5, "LISTED", 360);
        vehicle(107, "微澜", "林境 R6", "商务型", 7, "LISTED", 260);
    }

    private void stores() {
        db.update("""
                INSERT INTO store(id,city,name,address,phone) VALUES
                    (2,'天津','天津南站店','南站示范路 2 号','022-00000002'),
                    (3,'天津','滨海机场店','机场示范路 3 号','022-00000003'),
                    (4,'北京','北京南站店','南站示范路 4 号','010-00000004'),
                    (5,'北京','首都机场店','机场示范路 5 号','010-00000005'),
                    (6,'北京','朝阳中心店','朝阳区示范路 6 号','010-00000006')
                ON DUPLICATE KEY UPDATE id=store.id
                """);
        db.update("""
                INSERT INTO store_time_slot(store_id,start_hour)
                SELECT s.id,h.start_hour FROM store s JOIN store_time_slot h ON h.store_id=1
                WHERE s.id BETWEEN 2 AND 6 AND h.start_hour>=s.open_hour AND h.start_hour<s.close_hour
                ON DUPLICATE KEY UPDATE capacity=store_time_slot.capacity
                """);
    }

    private void account(String name, String nickname, String role) {
        String password = env.getRequiredProperty("DEMO_" + role + "_PASSWORD");
        if (password.length() < 12 || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("开发密码至少 12 个字符，最多 72 字节");
        }
        if (db.queryForObject("SELECT COUNT(*) FROM user_account WHERE username=?", Integer.class, name) == 0) {
            db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) VALUES (?,?,?,?,'ACTIVE')",
                    name, encoder.encode(password), nickname, role);
        }
    }

    private void vehicle(int id, String brand, String model, String category, int seats, String status, int price) {
        if (db.queryForObject("SELECT COUNT(*) FROM vehicle WHERE id=?", Integer.class, id) == 0) {
            db.update("""
                    INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?)
                    """, id, "DEMO-" + id, brand, model, category, seats, price, status, 1 + (id-101)%6, 1 + (id-101)%6);
            db.update("INSERT INTO vehicle_status_history(vehicle_id,status,valid_from) VALUES (?,?,CURRENT_TIMESTAMP(3))",
                    id, status);
        }
    }
}
