package com.example.app;

import com.example.app.db.enums.OrderStatus;
import com.example.app.db.repositories.OrderRepository;
import com.example.app.db.repositories.UserRepository;
import com.example.app.db.rows.UsersRow;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tests the application's own class over an executor without a database. */
class UserServiceTest {

    @Test
    void showsTheNameOfAUser() {
        UsersRow ada = new UsersRow(
            1L,
            "Ada Lovelace",
            "ada@example.com",
            OffsetDateTime.now(),
            36
        );
        FakeExecutor executor = new FakeExecutor(ada);
        UserService userService = new UserService(new UserRepository(executor));

        assertEquals("Ada Lovelace", userService.displayName("ada@example.com"));
        assertEquals(List.of("FindUserByEmail [ada@example.com]"), executor.calls);
    }

    /** The guide's notes on the values a call receives and on other calls. */
    @Test
    void recordsAnEnumAsUntypedTextAndRejectsOtherCalls() {
        FakeExecutor executor = new FakeExecutor("unused");
        OrderRepository orderRepository = new OrderRepository(executor);

        assertEquals(1, orderRepository.setOrderStatus(OrderStatus.PAID, 7L));
        assertEquals(List.of("SetOrderStatus [UntypedText[value=paid], 7]"), executor.calls);
        assertEquals(
            "GetOrder",
            assertThrows(UnsupportedOperationException.class, () -> orderRepository.getOrder(7L)).getMessage()
        );
    }
}
