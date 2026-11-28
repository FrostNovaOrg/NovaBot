package org.frostnova.nova.core.command;

import com.alibaba.fastjson2.JSON;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.plugin.command.CommandContext;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CommandContextSerializationTest {
    @RestController
    static class PluginController {
        @GetMapping("/context")
        public CommandContext context() {
            return new CommandContext("test", PushTargetType.GROUP, 1L, 2L, "help", List.of(), "/help");
        }
    }

    @Test
    void controllerReturnsPublicContextFields() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new PluginController()).build();
        var response = mvc.perform(get("/context")).andExpect(status().isOk()).andReturn().getResponse();

        assertEquals(Set.of("platform", "type", "num", "senderUid", "command", "args", "rawText",
                "admin", "channel", "messageId", "group"), JSON.parseObject(response.getContentAsString()).keySet());
    }
}
