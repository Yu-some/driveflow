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
        account("admin", "门店管理员", "ADMIN");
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
                    INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, id, "DEMO-" + id, brand, model, category, seats, price, status);
            db.update("INSERT INTO vehicle_status_history(vehicle_id,status,valid_from) VALUES (?,?,CURRENT_TIMESTAMP(3))",
                    id, status);
        }
    }
}
