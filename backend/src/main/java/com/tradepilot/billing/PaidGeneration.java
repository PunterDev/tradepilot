package com.tradepilot.billing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.entity.User;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/** Bound only during synchronous admission. Workers use the committed V032 debit ID. */
@Component
public final class PaidGeneration {
    private final Semaphore admissionSlots;
    private final UsageLimitService usage;
    private final TransactionTemplate transactions;
    private final ObjectMapper mapper;
    private static final ThreadLocal<Intent> CURRENT = new ThreadLocal<>();

    public PaidGeneration(UsageLimitService usage, TransactionTemplate transactions, ObjectMapper mapper,
                          com.zaxxer.hikari.HikariDataSource pool) {
        // Share the paid budget with workers, leaving headroom for ordinary reads. Wait
        // before checkout. The database owner lock still enforces credit admission.
        this.admissionSlots = new Semaphore(Math.max(1, pool.getMaximumPoolSize() - 1), true);
        this.usage = usage;
        this.transactions = transactions;
        this.mapper = mapper;
    }

    // Workers arrive without a transaction. CallerRuns and dispatch rejection run
    // inside admit after creation cleanup and must reuse the caller's slot.
    <T> T withSettlementSlot(Supplier<T> transaction) {
        boolean inline = CURRENT.get() != null;
        if (!inline) admissionSlots.acquireUninterruptibly();
        // A funded job still owes publication or reversal after an interrupted wait.
        boolean interrupted = Thread.interrupted();
        try {
            return transaction.get();
        } finally {
            if (!inline) admissionSlots.release();
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    public <T> T sync(User owner, String action, Object input, Supplier<T> work) {
        return admit(owner, action, input, () -> transactions.execute(status -> {
            usage.lockGeneration();
            return work.get();
        }));
    }

    public <T> T draft(User owner, String action, Object input, Supplier<T> work) {
        return admit(owner, action, input, () -> transactions.execute(status -> {
            usage.lockDraftOwner(owner.getId());
            return work.get();
        }));
    }

    public <T> T admit(User owner, String action, Object input, Supplier<T> work) {
        var http = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
        String key = http.getHeader("Idempotency-Key");
        if (key == null || !key.matches("[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}")
                || java.util.Collections.list(http.getHeaders("Idempotency-Key")).size() != 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Start a new request using the priced generation button.");
        }
        if (CURRENT.get() != null) throw new IllegalStateException("Nested generation");
        List<Runnable> telemetry = new ArrayList<>();
        try {
            String previous = http.getHeader("Previous-Report-Id");
            if (previous != null && (!previous.matches("[1-9][0-9]{0,18}")
                    || java.util.Collections.list(http.getHeaders("Previous-Report-Id")).size() != 1)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid saved report");
            }
            CURRENT.set(new Intent(previous, owner.getId(), "ai:" + UUID.fromString(key) + ":",
                    digest(mapper.writeValueAsBytes(new Object[]{owner.getId(), action, previous, input})), telemetry));
        } catch (java.io.IOException ex) {
            throw new IllegalArgumentException("Invalid generation request");
        }
        try {
            try {
                admissionSlots.acquire();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Generation interrupted before admission.");
            }
            try {
                return work.get();
            } finally {
                admissionSlots.release();
            }
        } finally {
            CURRENT.remove();
            // TransactionTemplate has now returned its connection, even on rollback.
            // Spring afterCommit callbacks can still hold it while a worker waits on us.
            telemetry.forEach(Runnable::run);
        }
    }

    public static void recordTelemetry(Runnable write) {
        Intent intent = current();
        if (intent != null && TransactionSynchronizationManager.isActualTransactionActive()) {
            intent.telemetry().add(write);
        } else {
            write.run();
        }
    }

    public static Object chartInput(String json, MultipartFile image) {
        if (image == null) return json;
        try {
            if (image.isEmpty() || image.getSize() > 5 * 1024 * 1024) throw new java.io.IOException();
            byte[] bytes = image.getBytes();
            try (var input = new javax.imageio.stream.MemoryCacheImageInputStream(new java.io.ByteArrayInputStream(bytes))) {
                var reader = javax.imageio.ImageIO.getImageReaders(input).next();
                try {
                    String type = "image/" + reader.getFormatName().toLowerCase(java.util.Locale.ROOT);
                    reader.setInput(input);
                    if (!("image/png".equals(type) || "image/jpeg".equals(type)) || !type.equals(image.getContentType())
                            || (long) reader.getWidth(0) * reader.getHeight(0) > 16000000L || reader.read(0) == null) {
                        throw new java.io.IOException();
                    }
                    return new Object[]{json, type, digest(bytes)};
                } finally {
                    reader.dispose();
                }
            }
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid PNG or JPEG, up to 5 MB and 16 megapixels.");
        }
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static void requirePrevious(Long reportId) {
        Intent intent = current();
        if (intent != null && !java.util.Objects.equals(intent.previous(), reportId == null ? null : reportId.toString())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A saved report changed. Review it before generating another.");
        }
    }

    record Intent(String previous, long owner, String prefix, String hash, List<Runnable> telemetry) {
        String marker() { return prefix + hash + ":"; }

        void check(long userId, AiCreditUsageRepository ledger) {
            if (userId != owner) throw new IllegalStateException("Unexpected credit owner");
            ledger.findFirstByUserIdAndMetadataStartingWith(owner, prefix).ifPresent(previous -> {
                throw new ResponseStatusException(HttpStatus.CONFLICT, previous.getMetadata().startsWith(marker())
                        ? "Already received. Check the saved report and balance before starting another request."
                        : "Request identity belongs to a different action.");
            });
        }
    }

    static Intent current() { return CURRENT.get(); }
}
