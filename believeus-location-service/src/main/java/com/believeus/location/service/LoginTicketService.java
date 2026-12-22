package com.believeus.location.service;

import com.believeus.location.model.LoginTicket;
import com.believeus.location.model.dto.UserProfileDto;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
@Slf4j
public class LoginTicketService {

    private static final int TICKET_VALIDITY_SECONDS = 120; // 2 minutes
    private static final int MAX_TICKETS = 500;

    private final Map<String, LoginTicket> ticketStore = new ConcurrentHashMap<>();

    public LoginTicket createTicket(String userId, String targetDeviceId, String targetDeviceName) {
        cleanExpiredTickets();
        enforceSizeCap();

        String ticketId = "tkt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expiresAt = now.plusSeconds(TICKET_VALIDITY_SECONDS);

        LoginTicket ticket = LoginTicket.builder()
                .ticketId(ticketId)
                .userId(userId)
                .targetDeviceId(targetDeviceId)
                .targetDeviceName(targetDeviceName != null && !targetDeviceName.isBlank() ? targetDeviceName : "Mobile App")
                .status(LoginTicket.TicketStatus.PENDING)
                .createdAt(now)
                .expiresAt(expiresAt)
                .build();

        ticketStore.put(ticketId, ticket);
        log.info("[LoginTicket] Created ticket '{}' for user '{}', target device '{}'", ticketId, userId, targetDeviceId);
        return ticket;
    }

    public LoginTicket getTicket(String ticketId) {
        if (ticketId == null) return null;
        LoginTicket ticket = ticketStore.get(ticketId);
        if (ticket == null) return null;

        if (ticket.getStatus() == LoginTicket.TicketStatus.PENDING && ticket.isExpired()) {
            ticket.setStatus(LoginTicket.TicketStatus.EXPIRED);
            log.info("[LoginTicket] Ticket '{}' expired.", ticketId);
        }
        return ticket;
    }

    public boolean resolveTicket(String ticketId, boolean approved, String token, UserProfileDto profile) {
        LoginTicket ticket = getTicket(ticketId);
        if (ticket == null || ticket.getStatus() != LoginTicket.TicketStatus.PENDING) {
            return false;
        }

        if (approved) {
            ticket.setStatus(LoginTicket.TicketStatus.APPROVED);
            ticket.setToken(token);
            ticket.setUserProfile(profile);
            log.info("[LoginTicket] Ticket '{}' resolved: APPROVED", ticketId);
        } else {
            ticket.setStatus(LoginTicket.TicketStatus.REJECTED);
            log.info("[LoginTicket] Ticket '{}' resolved: REJECTED", ticketId);
        }
        return true;
    }

    @Scheduled(fixedDelay = 60_000L)
    public void cleanExpiredTickets() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime cutoff = now.minusMinutes(5);
        ticketStore.entrySet().removeIf(entry -> {
            LoginTicket t = entry.getValue();
            if (t == null || t.getCreatedAt() == null) {
                return true;
            }
            if (t.getCreatedAt().isBefore(cutoff)) {
                return true;
            }
            // Drop expired/rejected tickets after a brief poll grace window (1 minute)
            if ((t.getStatus() == LoginTicket.TicketStatus.EXPIRED
                    || t.getStatus() == LoginTicket.TicketStatus.REJECTED)
                    && t.getCreatedAt().isBefore(now.minusSeconds(TICKET_VALIDITY_SECONDS + 60))) {
                return true;
            }
            return false;
        });
    }

    private void enforceSizeCap() {
        if (ticketStore.size() < MAX_TICKETS) {
            return;
        }
        int toRemove = ticketStore.size() - MAX_TICKETS + 1;
        ticketStore.entrySet().stream()
                .sorted(Comparator.comparing(e -> e.getValue().getCreatedAt()))
                .limit(toRemove)
                .map(Map.Entry::getKey)
                .toList()
                .forEach(ticketStore::remove);
    }
}
