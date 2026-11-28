package org.frostnova.nova.adapter.outbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OutboxConsolePageProviderTest {
    @Test
    void listsOutboxUnderPush() {
        assertEquals("push", new OutboxConsolePageProvider().parent());
    }
}
