package com.tradepilot.controller;

import com.tradepilot.dto.journal.JournalRequest;
import com.tradepilot.dto.journal.JournalResponse;
import com.tradepilot.entity.User;
import com.tradepilot.service.JournalService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/journals")
public class JournalController {
    private final JournalService journalService;

    public record Write(JournalRequest journal, String revision) {}

    @PostMapping
    public void legacySave() {
        throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.CONFLICT, "Refresh the application to edit journals safely.");
    }

    @GetMapping("/day")
    public JournalService.Editor read(@AuthenticationPrincipal User user, @RequestParam(required = false) Long accountId,
                                      @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return journalService.read(user, accountId, date);
    }

    @PostMapping("/day")
    public JournalService.Editor save(@RequestBody Write write, @AuthenticationPrincipal User user) {
        return journalService.save(user, write.journal(), write.revision());
    }

    @GetMapping
    public List<JournalResponse> getAll(@AuthenticationPrincipal User user) {
        return journalService.getAll(user);
    }

    @GetMapping("/by-date")
    public JournalResponse getByDate(@AuthenticationPrincipal User user, @RequestParam(required = false) Long accountId, @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return journalService.getByDate(user, accountId, date);
    }

    @java.lang.SuppressWarnings("all")
    public JournalController(final JournalService journalService) {
        this.journalService = journalService;
    }
}
