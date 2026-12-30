package com.driveflow.modules.order;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 防止后端请求 DTO 漏接前端已发送的 JSON 字段，导致合法请求被误判为 400。 */
class OrderControllerInputTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    @Test
    void quoteAndBookingAcceptUsePointsAndLegacyRequestsDefaultToFalse() throws Exception {
        var quote = json.readValue("""
                {"vehicleId":"101","usePoints":true}
                """, OrderController.QuoteInput.class);
        assertEquals("101", quote.vehicleId());
        assertTrue(quote.usePoints());

        var booking = json.readValue("""
                {"vehicleId":"101","quoteFingerprint":"fingerprint","usePoints":true}
                """, OrderController.BookingInput.class);
        assertEquals("fingerprint", booking.quoteFingerprint());
        assertTrue(booking.usePoints());

        var legacy = json.readValue("""
                {"vehicleId":"101"}
                """, OrderController.QuoteInput.class);
        assertFalse(legacy.usePoints());
    }

    @Test
    void unknownFieldsAreStillRejected() {
        assertThrows(UnrecognizedPropertyException.class, () -> json.readValue("""
                {"vehicleId":"101","unknownField":true}
                """, OrderController.QuoteInput.class));
    }
}
