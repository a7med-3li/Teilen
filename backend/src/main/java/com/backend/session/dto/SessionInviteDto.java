package com.backend.session.dto;

import java.util.UUID;

public record SessionInviteDto(
        UUID sessionId,
        String sessionName,
        String inviteCode,
        String inviteUri
) {
}
