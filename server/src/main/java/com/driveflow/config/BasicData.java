package com.driveflow.config;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import com.driveflow.modules.order.OrderData;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.user.entity.Account.UserView;
import com.driveflow.modules.user.file.FileStorageService;
import com.driveflow.modules.user.license.DriverLicenseData;
import com.driveflow.modules.user.license.DriverLicenseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;

import org.springframework.jdbc.core.JdbcTemplate;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.UUID;

/** F04/F07/F08/F10–F13. Standalone demonstration database only. */
@Component
@Order(2)
@ConditionalOnProperty(name = "driveflow.basic-enabled", havingValue = "true")
public class BasicData implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(BasicData.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final OrderService orders;
    private final DriverLicenseService licenses;
    private final FileStorageService files;

    public BasicData(JdbcTemplate db, TransactionTemplate tx, OrderService orders,
                        DriverLicenseService licenses, FileStorageService files) {
        this.db = db;
        this.tx = tx;
        this.orders = orders;
        this.licenses = licenses;
        this.files = files;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!"driveflow_basic".equals(db.queryForObject("SELECT DATABASE()", String.class)))
            throw new IllegalStateException("基础模式只能在独立的 driveflow_basic 库运行");
        db.execute("CREATE TABLE IF NOT EXISTS basic_manifest (id INT PRIMARY KEY, ready BOOLEAN NOT NULL)");
        db.update("INSERT IGNORE INTO basic_manifest VALUES (1,false)");
        tx.executeWithoutResult(status -> {
            if (Boolean.TRUE.equals(db.queryForObject(
                    "SELECT ready FROM basic_manifest WHERE id=1 FOR UPDATE", Boolean.class))) return;
            check("SELECT COUNT(*) FROM user_account", 2);
            check("SELECT COUNT(*) FROM store", 6);
            check("SELECT COUNT(*) FROM rental_order", 0);
            check("SELECT COUNT(*) FROM vehicle", 7);
            for (int i=1; i<100; i++) {
                db.update("INSERT INTO user_account(username,password_hash,nickname,role,status) SELECT ?,password_hash,?,'USER','ACTIVE' FROM user_account WHERE username='driver'",
                        "basic%03d".formatted(i), "开发用户%03d".formatted(i));
            }
            var locations = new ResourceDatabasePopulator(new ClassPathResource("basic/stores.sql"));
            locations.setSqlScriptEncoding("UTF-8");
            locations.execute(db.getDataSource());
            check("SELECT COUNT(*) FROM store",30);
            check("SELECT COUNT(DISTINCT city) FROM store",10);
            String[] models = {"晨露 A1", "轻舟 A2", "柠夏 A3", "云雀 A4", "深蓝 C1", "流金 C2", "白昼 C3", "暮影 C4", "林野 S1", "赤峰 S2", "星河 S3", "雪原 S4", "夜航 M1", "云帆 M2", "银湾 M3", "红杉 M4", "海盐 E1", "紫藤 E2", "墨石 E3", "冰川 E4"};
            String[] brands = {"青禾","逐光","远山","长风","微澜"};
            String[] categories = {"经济型","舒适型","SUV","商务型","新能源"};
            int[] prices = {139,219,289,389,249};
            int[] luggage = {280,420,550,710,390};
            for (int i=108; i<=200; i++) {
                int n=i-108, store=n<72 ? 7+n%24 : 1+n-72;
                int model=(n+5*(n/24))%models.length, type=model/4;
                db.update("""
                    INSERT INTO vehicle(id,plate_no,brand,model,category,seats,daily_price,status,home_store_id,current_store_id,energy,gearbox,luggage_l)
                    VALUES(?,?,?,?,?,?,?,'LISTED',?,?,?,'AUTO',?)
                    """,i,"BASIC-"+i,brands[type],models[model],categories[type],type==3 ? 7 : 5,
                    prices[type]+15*(model%4),store,store,type==4 ? "EV" : type==1 ? "HYBRID" : "PETROL",luggage[type]);
                db.update("INSERT INTO vehicle_status_history(vehicle_id,status,valid_from) VALUES (?,'LISTED',CURRENT_TIMESTAMP(3))",i);
            }
            LocalDate today=LocalDate.now(ZoneId.of("Asia/Shanghai"));
            UserView admin=user("admin");
            for (int i=0;i<100;i++) {
                UserView driver=user(i==0 ? "driver" : "basic%03d".formatted(i));
                verify(driver,admin,today);
                int vehicle=i<2 ? 101 : 101+i;
                long store=db.queryForObject("SELECT current_store_id FROM vehicle WHERE id=?",Long.class,vehicle);
                String id=String.valueOf(vehicle);
                for (int k=0;k<3;k++) {
                    var start=today.plusDays(2+4*k+(i==1 ? 14 : 0)).atTime(10,0)
                            .atZone(ZoneId.of("Asia/Shanghai")).toOffsetDateTime();
                    var end=start.plusDays(1);
                    var dates=new OrderData.Dates(id,null,null,start,end,store,store,null);
                    var quote=orders.quote(dates,Long.parseLong(driver.id()));
                    var booking=new OrderData.Booking(id,null,null,start,end,quote.quoteFingerprint(),store,store,null);
                    var order=orders.book(driver,UUID.randomUUID(),booking);
                    long number=Long.parseLong(order.id());
                    if (k==0) orders.cancel(number,driver,false,UUID.randomUUID(),new OrderData.Cancellation("行程调整",false));
                    else if (k==1 || i>=20) {
                        var decision=k==1 && i<30 ? OrderData.Decision.APPROVE : OrderData.Decision.REJECT;
                        orders.decide(number,admin,UUID.randomUUID(),new OrderData.Review(decision,
                                decision==OrderData.Decision.APPROVE ? "已核对资料" : "模拟门店运力不足"));
                    }
                }
                if (i%10==9) LOG.info("Basic users: {}/100",i+1);
            }
            check("SELECT COUNT(*) FROM vehicle",100);
            check("SELECT COUNT(DISTINCT model) FROM vehicle",26);
            check("SELECT COUNT(DISTINCT current_store_id) FROM vehicle WHERE status='LISTED'",30);
            check("SELECT COUNT(*) FROM user_account WHERE role='USER'",100);
            check("SELECT COUNT(*) FROM rental_order",300);
            check("SELECT COUNT(DISTINCT user_id) FROM rental_order",100);
            check("SELECT COUNT(*) FROM rental_order o JOIN ACT_RU_TASK t ON t.PROC_INST_ID_=o.process_id WHERE o.status='PENDING'",20);
            db.update("UPDATE basic_manifest SET ready=true WHERE id=1");
        });
        LOG.info("Basic ready: driveflow_basic");
    }

    private void check(String sql, int expected) {
        if (!Integer.valueOf(expected).equals(db.queryForObject(sql, Integer.class)))
            throw new IllegalStateException("基础库状态不符，停止导入，保留已有数据：" + sql);
    }

    private UserView user(String username) {
        return db.queryForObject("SELECT * FROM user_account WHERE username=?", (r,n) ->
                new UserView(r.getString("id"), username, r.getString("nickname"), null,
                        r.getString("role"), r.getString("status"), (Long)r.getObject("store_id")), username);
    }

    private void verify(UserView user, UserView admin, LocalDate day) {
        String front = Long.toString(files.uploadLicenseDocument(user, new SampleImage()).id());
        String back = Long.toString(files.uploadLicenseDocument(user, new SampleImage()).id());
        var record = licenses.submit(user, new DriverLicenseData.Submit("演示驾驶员" + user.id(),
                "TEST-ID-" + user.id(), "TEST-DL-" + user.id(), "C1", day.minusYears(2), day.plusYears(5), front, back));
        licenses.review(admin, record.id(), new DriverLicenseData.Review(true, "模拟资料", false));
    }

    // Same 8x8 synthetic test fixture as DriverLicenseIntegrationTest. No real identity documents.
    private static class SampleImage implements MultipartFile {
        private final byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=");
        public String getName() { return "file"; }
        public String getOriginalFilename() { return "demo.png"; }
        public String getContentType() { return "image/png"; }
        public boolean isEmpty() { return false; }
        public long getSize() { return png.length; }
        public byte[] getBytes() { return png.clone(); }
        public InputStream getInputStream() { return new ByteArrayInputStream(png); }
        public void transferTo(File dest) throws IOException { Files.write(dest.toPath(), png); }
    }
}
