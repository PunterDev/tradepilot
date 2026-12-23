package com.tradepilot.service;

import com.tradepilot.dto.journal.JournalRequest;
import com.tradepilot.dto.journal.JournalResponse;
import com.tradepilot.entity.JournalEntry;
import com.tradepilot.entity.TradingAccount;
import com.tradepilot.entity.User;
import com.tradepilot.repository.JournalEntryRepository;
import com.tradepilot.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Service
public class JournalService {
    private final JournalEntryRepository journalRepository;
    private final TradingAccountService tradingAccountService;

    private final UserRepository users;
    private final EntityManager entityManager;

    private final JournalRevision revisions;

    public record Editor(Long accountId, LocalDate date, JournalResponse entry, String revision) {}

    @Transactional(readOnly = true)
    public Editor read(User user, Long accountId, LocalDate date) {
        return editor(user, accountId, date, getByDate(user, accountId, date));
    }

    private Editor editor(User user, Long accountId, LocalDate date, JournalResponse entry) {
        return new Editor(accountId, date, entry, revisions.day(user.getId(), accountId, date, entry));
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public Editor save(User user, JournalRequest request, String revision) {
        if (request == null || request.journalDate() == null) throw new IllegalArgumentException("Journal date required");
        // Lock the owner even on first creation, when there is no journal row to lock.
        users.findByIdForUpdate(user.getId()).orElseThrow();
        final TradingAccount account = request.accountId() != null ? tradingAccountService.getAccountForImport(user, request.accountId()) : null;
        Optional<JournalEntry> existing = account == null ? journalRepository.findByUserAndAccountIsNullAndJournalDate(user, request.journalDate()) : journalRepository.findByUserAndAccountAndJournalDate(user, account, request.journalDate());
        JournalRevision.require(revisions.day(user.getId(), request.accountId(), request.journalDate(),
                existing.map(this::map).orElse(null)), revision);
        if (!existing.map(JournalEntry::getId).equals(Optional.ofNullable(request.expectedId()))
                || !existing.map(JournalEntry::getUpdatedAt).equals(Optional.ofNullable(request.expectedUpdatedAt()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Journal changed. Reload before saving.");
        }
        JournalEntry entry = existing.orElseGet(() -> JournalEntry.builder().user(user).account(account).journalDate(request.journalDate()).build());
        entry.setMood(request.mood());
        entry.setSetupQuality(request.setupQuality());
        entry.setMistakes(request.mistakes());
        entry.setLessonLearned(request.lessonLearned());
        entry.setNotes(request.notes());
        entry = journalRepository.saveAndFlush(entry);
        entityManager.refresh(entry); // Return the stored timestamp at database precision.
        return editor(user, request.accountId(), request.journalDate(), map(entry));
    }

    public List<JournalResponse> getAll(User user) {
        return journalRepository.findByUserOrderByJournalDateDesc(user).stream().map(this::map).toList();
    }

    public JournalResponse getByDate(User user, Long accountId, LocalDate date) {
        TradingAccount account = null;
        if (accountId != null) {
            account = tradingAccountService.getAccountForImport(user, accountId);
        }
        return (account == null ? journalRepository.findByUserAndAccountIsNullAndJournalDate(user, date) : journalRepository.findByUserAndAccountAndJournalDate(user, account, date)).map(this::map).orElse(null);
    }

    private JournalResponse map(JournalEntry entry) {
        return JournalResponse.builder().id(entry.getId()).accountId(entry.getAccount() == null ? null : entry.getAccount().getId()).journalDate(entry.getJournalDate()).mood(entry.getMood()).setupQuality(entry.getSetupQuality()).mistakes(entry.getMistakes()).lessonLearned(entry.getLessonLearned()).notes(entry.getNotes()).createdAt(entry.getCreatedAt()).updatedAt(entry.getUpdatedAt()).build();
    }

    @java.lang.SuppressWarnings("all")
    public JournalService(final JournalEntryRepository journalRepository, final TradingAccountService tradingAccountService,
                          UserRepository users, EntityManager entityManager, JournalRevision revisions) {
        this.revisions = revisions;
        this.users = users;
        this.entityManager = entityManager;
        this.journalRepository = journalRepository;
        this.tradingAccountService = tradingAccountService;
    }
}
