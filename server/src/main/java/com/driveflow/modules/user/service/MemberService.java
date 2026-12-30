package com.driveflow.modules.user.service;

import com.driveflow.common.PageResult;
import com.driveflow.modules.order.OrderData.Order;
import com.driveflow.modules.order.OrderService;
import com.driveflow.modules.order.OrderStatus;
import com.driveflow.modules.user.entity.Account.UserView;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/** C5 收藏、已结算订单评价、按结算实收整数元发放积分；不发券，券资格留给 B 的规则接口。 */
@Service
public class MemberService {
    private final JdbcClient db;
    private final OrderService orders;
    private final PointWalletService wallet;

    public MemberService(JdbcClient db, OrderService orders, PointWalletService wallet) {
        this.db = db;
        this.orders = orders;
        this.wallet = wallet;
    }

    public record ReviewInput(@NotNull @Min(1) @Max(5) Integer rating,
                              @NotNull @Size(max = 500) String content) {}
    public record ReviewView(long id, long orderId, long userId, long vehicleId, int rating,
                             String content, Instant createdAt) {}
    public record PointView(long id, long orderId, int points, String reason, Instant createdAt) {}
    public record Points(int total, List<PointView> entries) {}
    public record FavoriteView(long vehicleId, Instant createdAt) {}

    private static void userOnly(UserView actor) {
        if (actor == null || !"USER".equals(actor.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
    }

    @Transactional
    public void favorite(UserView actor, long vehicleId) {
        userOnly(actor);
        if (db.sql("SELECT COUNT(*) FROM vehicle WHERE id=?").param(vehicleId)
                .query(Long.class).single() == 0) throw new ResponseStatusException(NOT_FOUND, "VEHICLE_NOT_FOUND");
        db.sql("INSERT IGNORE INTO vehicle_favorite(user_id,vehicle_id) VALUES (?,?)")
                .params(Long.parseLong(actor.id()), vehicleId).update();
    }

    public void unfavorite(UserView actor, long vehicleId) {
        userOnly(actor);
        db.sql("DELETE FROM vehicle_favorite WHERE user_id=? AND vehicle_id=?")
                .params(Long.parseLong(actor.id()), vehicleId).update();
    }

    public List<FavoriteView> favorites(UserView actor) {
        userOnly(actor);
        return db.sql("""
                SELECT vehicle_id,created_at FROM vehicle_favorite WHERE user_id=? ORDER BY created_at DESC,vehicle_id
                """).param(Long.parseLong(actor.id())).query((rs, n) -> new FavoriteView(rs.getLong("vehicle_id"),
                rs.getTimestamp("created_at").toInstant())).list();
    }

    @Transactional
    public ReviewView review(UserView actor, long orderId, ReviewInput input) {
        userOnly(actor);
        Order order = orders.detail(orderId, actor, false);
        if (order.status() != OrderStatus.SETTLED) throw new ResponseStatusException(CONFLICT, "REVIEW_NOT_ALLOWED");
        String content = input.content().strip();
        if (content.isEmpty() || content.length() > 500) throw new ResponseStatusException(BAD_REQUEST, "INVALID_REVIEW");
        long userId = Long.parseLong(actor.id()), vehicleId = Long.parseLong(order.vehicleId());
        try {
            db.sql("INSERT INTO order_review(order_id,user_id,vehicle_id,rating,content) VALUES (?,?,?,?,?)")
                    .params(orderId, userId, vehicleId, input.rating(), content).update();
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(CONFLICT, "ALREADY_REVIEWED");
        }
        long id = db.sql("SELECT LAST_INSERT_ID()").query(Long.class).single();
        if (order.paidAmount() != null) awardPoints(userId, orderId, new BigDecimal(order.paidAmount()));
        return view(id);
    }

    private ReviewView view(long id) {
        return db.sql("SELECT id,order_id,user_id,vehicle_id,rating,content,created_at FROM order_review WHERE id=?")
                .param(id).query((rs, n) -> new ReviewView(rs.getLong("id"), rs.getLong("order_id"),
                        rs.getLong("user_id"), rs.getLong("vehicle_id"), rs.getInt("rating"),
                        rs.getString("content"), rs.getTimestamp("created_at").toInstant())).single();
    }

    public PageResult<ReviewView> vehicleReviews(long vehicleId, int page, int size) {
        long total = db.sql("SELECT COUNT(*) FROM order_review WHERE vehicle_id=?").param(vehicleId).query(Long.class).single();
        List<ReviewView> items = db.sql("""
                SELECT id,order_id,user_id,vehicle_id,rating,content,created_at FROM order_review
                 WHERE vehicle_id=:vehicleId ORDER BY id DESC LIMIT :size OFFSET :offset
                """).param("vehicleId", vehicleId).param("size", size).param("offset", (page - 1L) * size)
                .query((rs, n) -> new ReviewView(rs.getLong("id"), rs.getLong("order_id"), rs.getLong("user_id"),
                        rs.getLong("vehicle_id"), rs.getInt("rating"), rs.getString("content"),
                        rs.getTimestamp("created_at").toInstant())).list();
        return new PageResult<>(items, page, size, total);
    }

    /** 仅本人可见自己的评价；用于会员中心区分待评价订单与订单详情回显。 */
    public List<ReviewView> myReviews(UserView actor) {
        userOnly(actor);
        return db.sql("""
                SELECT id,order_id,user_id,vehicle_id,rating,content,created_at FROM order_review
                 WHERE user_id=? ORDER BY id DESC
                """).param(Long.parseLong(actor.id())).query((rs, n) -> new ReviewView(rs.getLong("id"),
                rs.getLong("order_id"), rs.getLong("user_id"), rs.getLong("vehicle_id"), rs.getInt("rating"),
                rs.getString("content"), rs.getTimestamp("created_at").toInstant())).list();
    }

    /** D 结算后也可调用；order_id 唯一保证重复事件只发一次。实收向下取整，每 1 元 1 分。 */
    public void awardSettlement(UserView ignoredSystemActor, long userId, long orderId, BigDecimal paidAmount) {
        if (paidAmount == null || paidAmount.signum() <= 0) return;
        awardPoints(userId, orderId, paidAmount);
    }

    private void awardPoints(long userId, long orderId, BigDecimal paidAmount) {
        int points = paidAmount.setScale(0, RoundingMode.FLOOR).intValue();
        if (points <= 0) return;
        db.sql("""
                INSERT IGNORE INTO loyalty_point_entry(user_id,order_id,points,reason)
                VALUES (?,?,?,'已结算订单消费积分')
                """).params(userId, orderId, points).update();
    }

    public Points points(UserView actor) {
        userOnly(actor);
        long userId = Long.parseLong(actor.id());
        List<PointView> entries = new ArrayList<>(db.sql("""
                SELECT id,order_id,points,reason,created_at FROM loyalty_point_entry WHERE user_id=?
                """).param(userId).query((rs, n) -> new PointView(rs.getLong("id"), rs.getLong("order_id"),
                rs.getInt("points"), rs.getString("reason"), rs.getTimestamp("created_at").toInstant())).list());
        for (var redemption : wallet.redemptions(userId)) {
            entries.add(new PointView(-2 * redemption.id(), redemption.orderId(), -redemption.points(),
                    "积分抵扣订单", redemption.createdAt()));
            if ("RELEASED".equals(redemption.status()) && redemption.releasedAt() != null) {
                entries.add(new PointView(-2 * redemption.id() - 1, redemption.orderId(), redemption.points(),
                        "订单关闭，积分退回", redemption.releasedAt()));
            }
        }
        entries.sort(Comparator.comparing(PointView::createdAt).reversed().thenComparing(PointView::id));
        return new Points(wallet.available(userId), entries);
    }
}
