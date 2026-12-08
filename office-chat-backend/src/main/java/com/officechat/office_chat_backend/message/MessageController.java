package com.officechat.office_chat_backend.message;

import com.officechat.office_chat_backend.message.dto.MessageRequest;
import com.officechat.office_chat_backend.message.dto.MessageResponse;
import com.officechat.office_chat_backend.message.dto.TypingRequest;
import com.officechat.office_chat_backend.message.dto.TypingEvent;
import com.officechat.office_chat_backend.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;

@Controller
@RequiredArgsConstructor
public class MessageController {

    private final MessageService messageService;
    private final SimpMessagingTemplate messagingTemplate;
    private final MessageBroadcaster broadcaster;
    private final com.officechat.office_chat_backend.conversation.ConversationService conversationService;

    @MessageMapping("/chat.send")
    public void sendMessage(@Payload MessageRequest request, Authentication authentication) {
        User sender = (User) authentication.getPrincipal();

        if (messageService.findAlreadySent(sender, request.clientId()).isPresent()) return; // a retry
        MessageResponse response = messageService.send(
                request.conversationId(), sender, request.content(), request.type(), request.attachmentId(),
                null, request.clientId()
        );

        broadcaster.broadcastNew(response);
    }

    // Client sends to: /app/chat.typing
    // Server broadcasts to: /topic/conversation.{id}.typing
    @MessageMapping("/chat.typing")
    public void typing(@Payload TypingRequest request, Authentication authentication) {
        if (authentication == null) return;
        User user = (User) authentication.getPrincipal();
        // Only members may announce typing, and only as themselves.
        if (!conversationService.isMember(request.conversationId(), user.getId())) return;
        TypingEvent event = new TypingEvent(
                request.conversationId(), user.getId(), user.getName(), request.typing(), request.threadRootId()
        );

        messagingTemplate.convertAndSend(
                "/topic/conversation." + request.conversationId() + ".typing", event
        );
    }
}