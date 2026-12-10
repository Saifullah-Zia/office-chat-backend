package com.officechat.office_chat_backend.conversation;

import com.officechat.office_chat_backend.IntegrationTestBase;
import com.officechat.office_chat_backend.message.MessageRepository;
import com.officechat.office_chat_backend.user.Role;
import com.officechat.office_chat_backend.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Who can read and write which chat, and the outbox's "never twice" guarantee. */
class ConversationAccessTest extends IntegrationTestBase {

    private static final String PW = "Correct-Horse-9";

    @Autowired MessageRepository messages;

    private String aliceToken, bobToken, eveToken;
    private long chatId;

    @BeforeEach
    void aliceAndBobChat() throws Exception {
        User alice = newUser("Alice", PW, Role.EMPLOYEE);
        User bob = newUser("Bob", PW, Role.EMPLOYEE);
        newUser("Eve", PW, Role.EMPLOYEE);
        aliceToken = login(alice, PW);
        bobToken = login(bob, PW);
        eveToken = login(users.findAll().stream().filter(u -> u.getName().equals("Eve")).reduce((a, b) -> b).orElseThrow(), PW);
        Number id = json(postJson("/api/conversations/direct", aliceToken, "{\"otherUserId\":" + bob.getId() + "}")
                .andExpect(status().isOk()), "$.id");
        chatId = id.longValue();
    }

    private String send(String text, String clientId) {
        return "{\"conversationId\":" + chatId + ",\"content\":\"" + text + "\""
                + (clientId != null ? ",\"clientId\":\"" + clientId + "\"" : "") + "}";
    }

    @Test
    void membersCanWriteAndRead() throws Exception {
        postJson("/api/conversations/" + chatId + "/messages", aliceToken, send("hi bob", null)).andExpect(status().isOk());
        var r = getAs("/api/conversations/" + chatId + "/messages", bobToken).andExpect(status().isOk());
        assertTrue(r.andReturn().getResponse().getContentAsString().contains("hi bob"));
    }

    @Test
    void outsiderCannotReadTheChat() throws Exception {
        postJson("/api/conversations/" + chatId + "/messages", aliceToken, send("private", null)).andExpect(status().isOk());
        var r = getAs("/api/conversations/" + chatId + "/messages", eveToken);
        int s = r.andReturn().getResponse().getStatus();
        assertTrue(s == 403 || s == 404, "an outsider got " + s);
        assertFalse(r.andReturn().getResponse().getContentAsString().contains("private"));
    }

    @Test
    void outsiderCannotWriteIntoTheChat() throws Exception {
        int s = postJson("/api/conversations/" + chatId + "/messages", eveToken, send("sneaky", null))
                .andReturn().getResponse().getStatus();
        assertTrue(s == 403 || s == 404, "an outsider got " + s);
        String history = getAs("/api/conversations/" + chatId + "/messages", aliceToken).andReturn().getResponse().getContentAsString();
        assertFalse(history.contains("sneaky"));
    }

    @Test
    void readStateShowsWhenEachMemberLastRead() throws Exception {
        postJson("/api/conversations/" + chatId + "/messages", aliceToken, send("did you see this", null)).andExpect(status().isOk());
        postJson("/api/conversations/" + chatId + "/read", bobToken, "{}").andExpect(status().isOk());
        String body = getAs("/api/conversations/" + chatId + "/read-state", aliceToken)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertTrue(body.contains("lastReadAt"), body);
        assertEquals(2, body.split("\"userId\"").length - 1, "one row per member: " + body);
    }

    @Test
    void outsiderCannotSeeReadState() throws Exception {
        int s = getAs("/api/conversations/" + chatId + "/read-state", eveToken).andReturn().getResponse().getStatus();
        assertTrue(s == 403 || s == 404, "an outsider got " + s);
    }

    @Test
    void outsiderDoesNotSeeTheChatInTheirList() throws Exception {
        String list = getAs("/api/conversations", eveToken).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertFalse(list.contains("\"id\":" + chatId + ","));
    }

    @Test
    void retryWithTheSameClientIdNeverMakesASecondCopy() throws Exception {
        String clientId = UUID.randomUUID().toString();
        Number first = json(postJson("/api/conversations/" + chatId + "/messages", aliceToken, send("once", clientId))
                .andExpect(status().isOk()), "$.id");
        // The reply was "lost"; the outbox sends it again with the same id.
        Number second = json(postJson("/api/conversations/" + chatId + "/messages", aliceToken, send("once", clientId))
                .andExpect(status().isOk()), "$.id");
        assertEquals(first.longValue(), second.longValue());
        assertEquals(clientId, json(getAs("/api/conversations/" + chatId + "/messages", aliceToken), "$[-1].clientId"));
        long copies = messages.findAll().stream()
                .filter(m -> clientId.equals(m.getClientId())).count();
        assertEquals(1, copies);
    }

    @Test
    void sameClientIdFromAnotherPersonIsTheirOwnMessage() throws Exception {
        String clientId = UUID.randomUUID().toString();
        Number a = json(postJson("/api/conversations/" + chatId + "/messages", aliceToken, send("from alice", clientId)), "$.id");
        Number b = json(postJson("/api/conversations/" + chatId + "/messages", bobToken, send("from bob", clientId)), "$.id");
        assertNotEquals(a.longValue(), b.longValue());
    }

    @Test
    void malformedClientIdIsIgnoredNotRejected() throws Exception {
        postJson("/api/conversations/" + chatId + "/messages", aliceToken, send("odd id", "x'; drop table--"))
                .andExpect(status().isOk());
    }
}
