package com.ticketing.application.payment.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import com.ticketing.api.reservation.dto.ReservationCreateRequest;
import com.ticketing.application.payment.service.PaymentService;
import com.ticketing.application.reservation.facade.ReservationFacade;
import com.ticketing.application.reservation.service.ReservationExpirationService;
import com.ticketing.domain.payment.model.Payment;
import com.ticketing.domain.payment.model.PaymentOutbox;
import com.ticketing.domain.reservation.model.Reservation;
import com.ticketing.domain.seat.model.Seat;
import com.ticketing.infrastructure.messaging.rabbitmq.PaymentMessageListener;
import com.ticketing.infrastructure.messaging.rabbitmq.PaymentMessageProducer;
import com.ticketing.infrastructure.messaging.rabbitmq.PaymentRequestedMessage;
import com.ticketing.infrastructure.persistence.payment.PaymentMapper;
import com.ticketing.infrastructure.persistence.payment.PaymentOutboxMapper;
import com.ticketing.infrastructure.persistence.reservation.ReservationMapper;
import com.ticketing.infrastructure.persistence.seat.mapper.SeatMapper;
import com.ticketing.support.DatabaseCleaner;
import com.ticketing.support.IntegrationTestSupport;
import com.ticketing.support.TicketingTestDataSetup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.apache.ibatis.session.SqlSessionFactory;
import org.testcontainers.containers.MariaDBContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.sql.DriverManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Execution(ExecutionMode.SAME_THREAD)
class PaymentOutboxIntegrationTest extends IntegrationTestSupport {
    private static final int CLAIM_WORKERS = 8;
    private static final MariaDBContainer<?> CLAIM_DATABASE = (MariaDBContainer<?>)
            ReflectionTestUtils.getField(IntegrationTestSupport.class, "MARIA_DB_CONTAINER");
    private static boolean unsafeToClean;
    private static Path claimEvidence;
    private ExecutorService claimWorkers;
    @Autowired
    private SqlSessionFactory sqlSessionFactory;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private HikariDataSource dataSource;
    @Autowired
    private PaymentOutboxProperties properties;
    @Autowired
    private PaymentService paymentService;
    @Autowired
    private ReservationFacade reservationFacade;
    @Autowired
    private TicketingTestDataSetup dataSetup;
    @Autowired
    private DatabaseCleaner databaseCleaner;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private PaymentOutboxMapper outboxMapper;
    @Autowired
    private PaymentMapper paymentMapper;
    @Autowired
    private PaymentOutboxRelay relay;
    @Autowired
    private PaymentMessageListener listener;
    @Autowired
    private ReservationExpirationService expirationService;
    @Autowired
    private ReservationMapper reservationMapper;
    @Autowired
    private SeatMapper seatMapper;
    @Autowired
    private ObjectMapper objectMapper;
    @MockitoSpyBean
    private PaymentOutboxStateService stateService;
    @MockitoBean
    private PaymentMessageProducer producer;
    private PaymentOutbox outbox;

    @BeforeEach
    void setUp() {
        assumeFalse(unsafeToClean, "Previous claim Workers did not terminate; fixture cleanup prohibited");
        databaseCleaner.execute();
        TicketingTestDataSetup.TestData data = dataSetup.setupConcertAndSeat();
        Long memberId = dataSetup.setupMembers(1).get(0);
        ReservationCreateRequest request = new ReservationCreateRequest();
        ReflectionTestUtils.setField(request, "scheduleId", data.scheduleId());
        ReflectionTestUtils.setField(request, "seatId", data.seatId());
        Long reservationId = reservationFacade.reserve(memberId, request).getReservationId();
        paymentService.requestAsync(memberId, reservationId);
        outbox = stateService.findReadyCandidates().get(0);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        stopClaimWorkers();
        assumeFalse(unsafeToClean, "Claim Workers still running; fixture cleanup prohibited");
        databaseCleaner.execute();
    }

    @Test
    void onlyOneConcurrentWorkerCanClaimTheSameEvent() throws Exception {
        verifyOriginalClaimRound("original-single");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OUTBOX_CLAIM_DIAGNOSTICS", matches = "true")
    void observesLiveClaimLocks() throws Exception {
        Path evidence = Files.createTempDirectory(claimEvidence(), "controlled-live-");
        String before = jdbcTemplate.queryForMap("SHOW GLOBAL STATUS LIKE 'Innodb_deadlocks'").get("Value").toString();
        claimWorkers = Executors.newFixedThreadPool(2);
        ExecutorService probeExecutor = Executors.newSingleThreadExecutor();
        List<Future<ClaimOutcome>> futures = new ArrayList<>();
        try (var anchor = DriverManager.getConnection(CLAIM_DATABASE.getJdbcUrl(), "root", CLAIM_DATABASE.getPassword());
             var connection = DriverManager.getConnection(CLAIM_DATABASE.getJdbcUrl(), "root", CLAIM_DATABASE.getPassword())) {
            JdbcTemplate observer = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            anchor.setAutoCommit(false);
            try {
                // An extra PRIMARY record lock makes intermediate waits observable. This is not the natural trial.
                try (var lock = anchor.prepareStatement("SELECT id FROM payment_outbox WHERE id = ? FOR UPDATE")) {
                    lock.setLong(1, outbox.getId());
                    try (var rows = lock.executeQuery()) { assertThat(rows.next()).isTrue(); }
                }
                futures.add(claimWorkers.submit(() -> observedClaim(0)));
                List<Map<String, Object>> first = waitForClaimWaits(observer, 1);
                writeEvidence(evidence.resolve("first-worker-waits.json"), first);
                writeEvidence(evidence.resolve("first-raw-waits.json"), observer.queryForList("SELECT * FROM information_schema.INNODB_LOCK_WAITS"));
                writeEvidence(evidence.resolve("first-transactions.json"), observer.queryForList("SELECT * FROM information_schema.INNODB_TRX"));
                writeEvidence(evidence.resolve("first-processlist.json"), observer.queryForList("SHOW FULL PROCESSLIST"));
                writeEvidence(evidence.resolve("anchor.json"), Map.of("autoCommit", anchor.getAutoCommit(),
                        "database", anchor.getCatalog(), "workerDone", futures.get(0).isDone()));
                if (futures.get(0).isDone()) writeEvidence(evidence.resolve("early-worker.json"), futures.get(0).get().details());
                assertThat(first).hasSizeGreaterThanOrEqualTo(1);
                futures.add(claimWorkers.submit(() -> observedClaim(1)));
                List<Map<String, Object>> both = waitForClaimWaits(observer, 2);
                writeEvidence(evidence.resolve("both-workers-waits.json"), both);
                writeEvidence(evidence.resolve("live-locks.json"), observer.queryForList("SELECT * FROM information_schema.INNODB_LOCKS"));
                writeEvidence(evidence.resolve("live-transactions.json"), observer.queryForList("SELECT * FROM information_schema.INNODB_TRX"));
                assertThat(both).hasSizeGreaterThanOrEqualTo(2);
                assertThat(both).allSatisfy(row -> assertThat(row.get("requested_index")).isEqualTo("PRIMARY"));
                assertThat(observer.queryForList("SELECT lock_index FROM information_schema.INNODB_LOCKS"))
                        .allSatisfy(row -> assertThat(row.get("lock_index")).isEqualTo("PRIMARY"));
                long targetConnection = ((Number) both.stream()
                        .filter(row -> "PRIMARY".equals(row.get("requested_index")))
                        .findFirst().orElseThrow().get("waiting_connection")).longValue();
                // SHOW EXPLAIN requests may wait for the target; never wait on the probe while holding the anchor.
                Future<Map<String, Object>> probe = probeExecutor.submit(() -> {
                    try (var probeConnection = DriverManager.getConnection(CLAIM_DATABASE.getJdbcUrl(), "root", CLAIM_DATABASE.getPassword())) {
                        JdbcTemplate probeJdbc = new JdbcTemplate(new SingleConnectionDataSource(probeConnection, true));
                        Map<String, Object> plan = new LinkedHashMap<>();
                        plan.put("connectionId", targetConnection);
                        try {
                            plan.put("plan", probeJdbc.queryForList("SHOW EXPLAIN FOR " + targetConnection));
                            plan.put("warnings", probeJdbc.queryForList("SHOW WARNINGS"));
                        } catch (RuntimeException unavailable) {
                            plan.put("error", unavailable.toString());
                        }
                        return plan;
                    }
                });
                long probeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                List<Map<String, Object>> pending;
                do {
                    pending = observer.queryForList("SELECT ID,STATE,INFO FROM information_schema.PROCESSLIST "
                            + "WHERE INFO = ?", "SHOW EXPLAIN FOR " + targetConnection);
                    if (!pending.isEmpty()) break;
                    Thread.sleep(10);
                } while (System.nanoTime() < probeDeadline);
                writeEvidence(evidence.resolve("probe-before-release.json"), pending);
                assertThat(pending).as("SHOW EXPLAIN requested before anchor release").isNotEmpty();
                anchor.commit();
                List<ClaimOutcome> outcomes = new ArrayList<>();
                for (Future<ClaimOutcome> future : futures) outcomes.add(future.get(15, TimeUnit.SECONDS));
                stopClaimWorkers();
                Map<String, Object> livePlan = probe.get(5, TimeUnit.SECONDS);
                writeEvidence(evidence.resolve("live-explain.json"), livePlan);
                writeEvidence(evidence.resolve("workers.json"), outcomes.stream().map(ClaimOutcome::details).toList());
                saveInnoDbReport(evidence);
                String after = jdbcTemplate.queryForMap("SHOW GLOBAL STATUS LIKE 'Innodb_deadlocks'").get("Value").toString();
                writeEvidence(evidence.resolve("result.json"), Map.of("controlled", true,
                        "deadlocksBefore", Long.parseLong(before), "deadlocksAfter", Long.parseLong(after),
                        "successes", outcomes.stream().filter(outcome -> outcome.claim() != null).count(),
                        "workerExceptions", outcomes.stream().filter(outcome -> outcome.failure() != null).count()));
                writeEvidence(evidence.resolve("after.json"), claimStates());
                assertThat(livePlan).containsKey("plan").doesNotContainKey("error");
                assertThat((List<?>) livePlan.get("plan")).isNotEmpty().allSatisfy(row ->
                        assertThat(((Map<?, ?>) row).get("key")).isEqualTo("PRIMARY"));
                assertThat(Long.parseLong(after)).isEqualTo(Long.parseLong(before));
                assertThat(outcomes.stream().filter(outcome -> outcome.claim() != null).count()).isEqualTo(1);
                assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
                assertThat(outcomes.stream().filter(outcome -> outcome.claim() == null).count()).isEqualTo(1);
            } finally {
                anchor.rollback();
                stopClaimWorkers();
                probeExecutor.shutdownNow();
                assertThat(probeExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    private ClaimOutcome observedClaim(int worker) {
        try {
            return new ClaimOutcome(worker, outbox.getId(), stateService.tryClaim(outbox.getId()).orElse(null), null);
        } catch (Exception failure) {
            return new ClaimOutcome(worker, outbox.getId(), null, failure);
        }
    }

    private List<Map<String, Object>> waitForClaimWaits(JdbcTemplate observer, int minimum) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
        List<Map<String, Object>> waits;
        do {
            waits = observer.queryForList("SELECT w.requesting_trx_id, w.blocking_trx_id, "
                    + "r.trx_mysql_thread_id AS waiting_connection, b.trx_mysql_thread_id AS blocking_connection, "
                    + "l.lock_index AS requested_index, l.lock_mode AS requested_mode, "
                    + "held.lock_index AS blocking_index, held.lock_mode AS blocking_mode "
                    + "FROM information_schema.INNODB_LOCK_WAITS w "
                    + "JOIN information_schema.INNODB_TRX r ON r.trx_id=w.requesting_trx_id "
                    + "JOIN information_schema.INNODB_TRX b ON b.trx_id=w.blocking_trx_id "
                    + "JOIN information_schema.INNODB_LOCKS l ON l.lock_id=w.requested_lock_id "
                    + "JOIN information_schema.INNODB_LOCKS held ON held.lock_id=w.blocking_lock_id");
            if (waits.size() >= minimum) return waits;
            // MariaDB 10.6 trx0i_s cache needs >100ms idle between reads to refresh.
            Thread.sleep(150);
        } while (System.nanoTime() < deadline);
        return waits;
    }

    @RepeatedTest(10)
    @EnabledIfEnvironmentVariable(named = "OUTBOX_CLAIM_DIAGNOSTICS", matches = "true")
    void repeatsOriginalClaimConditions(RepetitionInfo repetition) throws Exception {
        verifyOriginalClaimRound("original-repeat-" + repetition.getCurrentRepetition());
    }

    @RepeatedTest(10)
    @EnabledIfEnvironmentVariable(named = "OUTBOX_CLAIM_DIAGNOSTICS", matches = "true")
    void onlyOneWorkerClaimsTheSameEventInLargeBacklog(RepetitionInfo repetition) throws Exception {
        addReadyEvents(999);
        verifyConcurrentClaims("same-1000-" + repetition.getCurrentRepetition(),
                Collections.nCopies(CLAIM_WORKERS, outbox.getId()));
    }

    @RepeatedTest(10)
    @EnabledIfEnvironmentVariable(named = "OUTBOX_CLAIM_DIAGNOSTICS", matches = "true")
    void differentEventsCanBeClaimedConcurrentlyInLargeBacklog(RepetitionInfo repetition) throws Exception {
        addReadyEvents(999);
        List<Long> ids = jdbcTemplate.queryForList("SELECT id FROM payment_outbox ORDER BY id LIMIT ?",
                Long.class, CLAIM_WORKERS);
        verifyConcurrentClaims("distinct-1000-" + repetition.getCurrentRepetition(), ids);
    }

    @ParameterizedTest(name = "rejects {0}")
    @ValueSource(strings = {"PROCESSING", "PUBLISHED", "PARKED", "READY_FUTURE", "READY_LIMIT"})
    void rejectsNonRunnableClaimsWithoutChangingState(String fixture) {
        switch (fixture) {
            case "PROCESSING" -> stateService.tryClaim(outbox.getId()).orElseThrow();
            case "PUBLISHED" -> {
                PaymentOutbox claimed = stateService.tryClaim(outbox.getId()).orElseThrow();
                assertThat(stateService.markPublished(claimed)).isTrue();
            }
            case "PARKED" -> jdbcTemplate.update("UPDATE payment_outbox SET status='PARKED', attempt_count=? WHERE id=?",
                    properties.getMaxAttempts(), outbox.getId());
            case "READY_FUTURE" -> jdbcTemplate.update("UPDATE payment_outbox SET available_at=TIMESTAMPADD(MINUTE,1,CURRENT_TIMESTAMP(6)) WHERE id=?", outbox.getId());
            case "READY_LIMIT" -> jdbcTemplate.update("UPDATE payment_outbox SET attempt_count=? WHERE id=?",
                    properties.getMaxAttempts(), outbox.getId());
            default -> throw new IllegalArgumentException(fixture);
        }
        List<Map<String, Object>> before = claimStates();
        assertThat(stateService.tryClaim(outbox.getId())).isEmpty();
        assertThat(claimStates()).isEqualTo(before);
    }

    @Test
    void expiredClaimCanBeReplacedButOldTokenCannotUpdateIt() {
        PaymentOutbox original = stateService.tryClaim(outbox.getId()).orElseThrow();
        assertThat(stateService.recoverExpiredClaim(original)).isFalse();
        expireClaim();
        assertThat(stateService.recoverExpiredClaim(original)).isTrue();
        assertThat(reload().getAttemptCount()).isEqualTo(1);
        makeReadyNow();
        PaymentOutbox replacement = stateService.tryClaim(outbox.getId()).orElseThrow();

        assertThat(replacement.getClaimToken()).isNotEqualTo(original.getClaimToken());
        assertThat(stateService.markPublished(original)).isFalse();
        assertThat(stateService.markFailed(original, "late failure")).isFalse();
        assertThat(stateService.recoverExpiredClaim(original)).isFalse();
        assertThat(reload().getClaimToken()).isEqualTo(replacement.getClaimToken());
        assertThat(stateService.markPublished(replacement)).isTrue();
    }

    @Test
    void parksAfterTenthFailureAndDoesNotChangePaymentStatus() {
        jdbcTemplate.update("UPDATE payment_outbox SET attempt_count = 9 WHERE id = ?", outbox.getId());
        PaymentOutbox claimed = stateService.tryClaim(outbox.getId()).orElseThrow();
        assertThat(claimed.getAttemptCount()).isEqualTo(10);
        stateService.markFailed(claimed, "broker unavailable");

        assertThat(reload().getStatus()).isEqualTo(PaymentOutbox.Status.PARKED);
        assertThat(stateService.findReadyCandidates()).isEmpty();
        assertThat(paymentMapper.findById(outbox.getPaymentId()).orElseThrow().getStatus())
                .isEqualTo(Payment.PaymentStatus.PENDING);
    }

    @Test
    void parksExpiredTenthClaimWithoutResettingAttempts() {
        jdbcTemplate.update("UPDATE payment_outbox SET attempt_count = 9 WHERE id = ?", outbox.getId());
        PaymentOutbox claimed = stateService.tryClaim(outbox.getId()).orElseThrow();
        expireClaim();
        stateService.recoverExpiredClaim(claimed);
        assertThat(reload().getStatus()).isEqualTo(PaymentOutbox.Status.PARKED);
        assertThat(reload().getAttemptCount()).isEqualTo(10);
    }

    @Test
    void schedulesRetryInTheFutureAndKeepsPayloadUnchanged() {
        PaymentOutbox claimed = stateService.tryClaim(outbox.getId()).orElseThrow();
        stateService.markFailed(claimed, "not confirmed");
        PaymentOutbox ready = reload();
        assertThat(ready.getStatus()).isEqualTo(PaymentOutbox.Status.READY);
        assertThat(ready.getAvailableAt()).isAfter(ready.getUpdatedAt());
        assertThat(ready.getPayload()).isEqualTo(outbox.getPayload());
        assertThat(ready.getClaimToken()).isNull();
        assertThat(stateService.findReadyCandidates()).isEmpty();
    }

    @Test
    void resultStorageFailureCausesSafeRedeliveryOutsideDatabaseTransaction() throws Exception {
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            PaymentOutbox claimed = invocation.getArgument(0);
            listener.handlePaymentRequested(objectMapper.readValue(claimed.getPayload(), PaymentRequestedMessage.class));
            return null;
        }).when(producer).publish(any(PaymentOutbox.class));
        doThrow(new IllegalStateException("result storage unavailable"))
                .doCallRealMethod().when(stateService).markPublished(any(PaymentOutbox.class));

        relay.runOnce();
        assertThat(reload().getStatus()).isEqualTo(PaymentOutbox.Status.PROCESSING);
        Payment completed = paymentMapper.findById(outbox.getPaymentId()).orElseThrow();
        LocalDateTime paidAt = completed.getPaidAt();
        assertThat(completed.getStatus()).isEqualTo(Payment.PaymentStatus.COMPLETED);

        expireClaim();
        relay.runOnce();
        assertThat(reload().getStatus()).isEqualTo(PaymentOutbox.Status.READY);
        makeReadyNow();
        relay.runOnce();

        assertThat(reload().getStatus()).isEqualTo(PaymentOutbox.Status.PUBLISHED);
        assertThat(reload().getAttemptCount()).isEqualTo(2);
        assertThat(paymentMapper.findById(outbox.getPaymentId()).orElseThrow().getPaidAt()).isEqualTo(paidAt);
        verify(producer, times(2)).publish(any(PaymentOutbox.class));
    }

    @Test
    void concurrentExpirationAndDeliveryKeepReservationAndPaymentConsistent() throws Exception {
        PaymentRequestedMessage message = objectMapper.readValue(outbox.getPayload(), PaymentRequestedMessage.class);
        Reservation reservation = reservationMapper.findById(message.reservationId());
        ReflectionTestUtils.setField(reservation, "expiredAt", LocalDateTime.now().minusMinutes(1));
        reservationMapper.update(reservation);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> expiration = executor.submit(() -> {
                start.await();
                expirationService.expirePendingReservation(message.reservationId());
                return null;
            });
            Future<?> delivery = executor.submit(() -> {
                start.await();
                listener.handlePaymentRequested(message);
                return null;
            });
            start.countDown();
            expiration.get(15, TimeUnit.SECONDS);
            delivery.get(15, TimeUnit.SECONDS);
            assertThat(paymentMapper.findById(outbox.getPaymentId()).orElseThrow().getStatus())
                    .isEqualTo(Payment.PaymentStatus.FAILED);
            assertThat(reservationMapper.findById(reservation.getReservationId()).getStatus())
                    .isEqualTo(Reservation.ReservationStatus.CANCELLED);
            assertThat(seatMapper.findById(reservation.getSeatId()).orElseThrow().getStatus())
                    .isEqualTo(Seat.SeatStatus.AVAILABLE);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    // Preserve the original pool size, submit/start order and Future checks. Observe only after Workers stop.
    private void verifyOriginalClaimRound(String name) throws Exception {
        assertThat(dataSource.getMaximumPoolSize()).isEqualTo(5);
        String deadlocksBefore = jdbcTemplate.queryForMap("SHOW GLOBAL STATUS LIKE 'Innodb_deadlocks'").get("Value").toString();
        claimWorkers = Executors.newFixedThreadPool(CLAIM_WORKERS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Optional<PaymentOutbox>>> futures = new ArrayList<>();
        Throwable trialFailure = null;
        try {
            for (int worker = 0; worker < CLAIM_WORKERS; worker++) {
                futures.add(claimWorkers.submit(() -> {
                    start.await();
                    return stateService.tryClaim(outbox.getId());
                }));
            }
            start.countDown();
            int successfulClaims = 0;
            for (Future<Optional<PaymentOutbox>> future : futures) {
                if (future.get(15, TimeUnit.SECONDS).isPresent()) successfulClaims++;
            }
            assertThat(successfulClaims).isEqualTo(1);
            assertThat(reload().getAttemptCount()).isEqualTo(1);
        } catch (Exception | AssertionError failure) {
            trialFailure = failure;
            throw failure;
        } finally {
            start.countDown();
            stopClaimWorkers();
            try {
                Path evidence = Files.createTempDirectory(claimEvidence(), name + "-");
                List<ClaimOutcome> outcomes = new ArrayList<>();
                for (int worker = 0; worker < futures.size(); worker++) {
                    try {
                        outcomes.add(new ClaimOutcome(worker, outbox.getId(), futures.get(worker).get(1, TimeUnit.SECONDS).orElse(null), null));
                    } catch (Exception failure) {
                        outcomes.add(new ClaimOutcome(worker, outbox.getId(), null,
                                failure instanceof ExecutionException ? failure.getCause() : failure));
                    }
                }
                writeEvidence(evidence.resolve("workers.json"), outcomes.stream().map(ClaimOutcome::details).toList());
                // Collect even on success so this observation path is verified and old reports can be distinguished.
                saveInnoDbReport(evidence);
                String deadlocksAfter = jdbcTemplate.queryForMap("SHOW GLOBAL STATUS LIKE 'Innodb_deadlocks'").get("Value").toString();
                writeEvidence(evidence.resolve("result.json"), Map.of("passed", trialFailure == null,
                        "deadlocksBefore", Long.parseLong(deadlocksBefore), "deadlocksAfter", Long.parseLong(deadlocksAfter),
                        "rows", 1, "hikariMaximumPoolSize", dataSource.getMaximumPoolSize(),
                        "successes", outcomes.stream().filter(outcome -> outcome.claim() != null).count(),
                        "workerExceptions", outcomes.stream().filter(outcome -> outcome.failure() != null).count()));
                writeEvidence(evidence.resolve("after.json"), claimStates());
                writeEvidence(evidence.resolve("indexes-after.json"), jdbcTemplate.queryForList("SHOW INDEX FROM payment_outbox"));
                // This plan is explicitly post-execution; it is not the failed statement's live plan.
                explainClaim(evidence, outbox.getId());
                Files.move(evidence.resolve("explain.json"), evidence.resolve("explain-after.json"));
            } catch (Exception collectionFailure) {
                if (trialFailure == null) throw collectionFailure;
                trialFailure.addSuppressed(collectionFailure);
            }
        }
    }

    private void saveInnoDbReport(Path evidence) throws Exception {
        var report = CLAIM_DATABASE.execInContainer("sh", "-c",
                "mariadb --batch --raw -uroot -p\"${MARIADB_ROOT_PASSWORD:-$MYSQL_ROOT_PASSWORD}\" -e 'SHOW ENGINE INNODB STATUS'");
        Files.writeString(evidence.resolve("innodb-status.txt"), report.getStdout());
        Files.writeString(evidence.resolve("innodb-stderr.txt"), report.getStderr());
        assertThat(report.getExitCode()).as("InnoDB diagnostic collection").isZero();
    }

    // Only fixture creation uses batch SQL. Claims always go through the real transaction proxy.
    private void addReadyEvents(int count) throws Exception {
        Payment payment = paymentMapper.findById(outbox.getPaymentId()).orElseThrow();
        Reservation reservation = reservationMapper.findById(payment.getReservationId());
        long seatBase = jdbcTemplate.queryForObject("SELECT MAX(seat_id) FROM seats", Long.class);
        long reservationBase = jdbcTemplate.queryForObject("SELECT MAX(reservation_id) FROM reservations", Long.class);
        long paymentBase = jdbcTemplate.queryForObject("SELECT MAX(payment_id) FROM payments", Long.class);
        long eventBase = jdbcTemplate.queryForObject("SELECT MAX(id) FROM payment_outbox", Long.class);
        List<Object[]> seats = new ArrayList<>(), reservations = new ArrayList<>();
        List<Object[]> payments = new ArrayList<>(), events = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            String eventId = UUID.randomUUID().toString(), attemptId = UUID.randomUUID().toString();
            seats.add(new Object[]{seatBase + i, reservation.getScheduleId(), i + 1, payment.getAmount(), payment.getMemberId()});
            reservations.add(new Object[]{reservationBase + i, payment.getMemberId(), reservation.getScheduleId(),
                    seatBase + i, reservation.getExpiredAt()});
            payments.add(new Object[]{paymentBase + i, attemptId, reservationBase + i, payment.getMemberId(), payment.getAmount()});
            String payload = objectMapper.writeValueAsString(new PaymentRequestedMessage(eventId, attemptId, 1,
                    paymentBase + i, reservationBase + i, payment.getMemberId()));
            events.add(new Object[]{eventBase + i, eventId, paymentBase + i, attemptId, payload});
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.batchUpdate("INSERT INTO seats(seat_id,schedule_id,seat_no,grade,price,member_id,status) "
                    + "VALUES(?,?,?,'VIP',?,?,'TEMPORARY')", seats);
            jdbcTemplate.batchUpdate("INSERT INTO reservations(reservation_id,member_id,schedule_id,seat_id,status,expired_at) "
                    + "VALUES(?,?,?,?,'PENDING',?)", reservations);
            jdbcTemplate.batchUpdate("INSERT INTO payments(payment_id,attempt_id,reservation_id,member_id,amount,status) "
                    + "VALUES(?,?,?,?,?,'PENDING')", payments);
            jdbcTemplate.batchUpdate("INSERT INTO payment_outbox(id,event_id,payment_id,attempt_id,event_type,schema_version,payload) "
                    + "VALUES(?,?,?,?,'PAYMENT_REQUESTED',1,?)", events);
            jdbcTemplate.update("UPDATE concert_schedules SET total_seats = total_seats + ? WHERE schedule_id = ?",
                    count, reservation.getScheduleId());
        });
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_outbox", Integer.class)).isEqualTo(count + 1);
    }

    private void verifyConcurrentClaims(String name, List<Long> ids) throws Exception {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(dataSource.getMaximumPoolSize()).isEqualTo(5);
        Path evidence = Files.createDirectory(claimEvidence().resolve(name));
        List<Map<String, Object>> before = claimStates();
        assertThat(before).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("READY");
            assertThat(((Number) row.get("attempt_count")).intValue()).isZero();
            assertThat(row.get("claim_token")).isNull();
        });
        writeEvidence(evidence.resolve("before.json"), before);
        writeEvidence(evidence.resolve("indexes.json"), jdbcTemplate.queryForList("SHOW INDEX FROM payment_outbox"));
        writeEvidence(evidence.resolve("table-status.json"), jdbcTemplate.queryForList("SHOW TABLE STATUS LIKE 'payment_outbox'"));
        explainClaim(evidence, ids.get(0));
        List<ClaimOutcome> outcomes = concurrentClaims(ids);
        writeEvidence(evidence.resolve("workers.json"), outcomes.stream().map(ClaimOutcome::details).toList());
        if (outcomes.stream().anyMatch(outcome -> outcome.failure() != null)) {
            saveInnoDbReport(evidence);
        }
        List<Map<String, Object>> after = claimStates();
        writeEvidence(evidence.resolve("after.json"), after);
        boolean passed = false;
        try {
            outcomes.forEach(outcome -> assertThat(outcome.failure())
                    .as("worker %s, id %s", outcome.worker(), outcome.id()).isNull());
            List<ClaimOutcome> successful = outcomes.stream().filter(outcome -> outcome.claim() != null).toList();
            assertThat(successful).hasSize((int) ids.stream().distinct().count());
            Map<Long, String> tokens = successful.stream().collect(Collectors.toMap(
                    ClaimOutcome::id, outcome -> outcome.claim().getClaimToken()));
            Map<Long, Map<String, Object>> initial = before.stream().collect(Collectors.toMap(
                    row -> ((Number) row.get("id")).longValue(), row -> row));
            for (Map<String, Object> row : after) {
                long id = ((Number) row.get("id")).longValue();
                if (!tokens.containsKey(id)) {
                    assertThat(row).isEqualTo(initial.get(id));
                    continue;
                }
                assertThat(row.get("status")).isEqualTo("PROCESSING");
                assertThat(((Number) row.get("attempt_count")).intValue()).isEqualTo(1);
                assertThat(tokens.get(id)).isNotBlank();
                assertThat(row.get("claim_token")).isEqualTo(tokens.get(id));
                assertThat(((Number) row.get("lease_valid")).intValue()).isEqualTo(1);
                assertThat(row.get("payload")).isEqualTo(initial.get(id).get("payload"));
            }
            passed = true;
        } finally {
            writeEvidence(evidence.resolve("result.json"), Map.of("passed", passed, "rows", before.size(),
                    "targets", ids, "successes", outcomes.stream().filter(outcome -> outcome.claim() != null).count()));
        }
    }

    private List<ClaimOutcome> concurrentClaims(List<Long> ids) throws Exception {
        claimWorkers = Executors.newFixedThreadPool(CLAIM_WORKERS);
        CountDownLatch ready = new CountDownLatch(CLAIM_WORKERS), start = new CountDownLatch(1);
        List<Future<ClaimOutcome>> futures = new ArrayList<>();
        try {
            for (int worker = 0; worker < CLAIM_WORKERS; worker++) {
                int number = worker;
                long id = ids.get(worker);
                futures.add(claimWorkers.submit(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(10, TimeUnit.SECONDS)) throw new TimeoutException("Claim start signal timed out");
                        return new ClaimOutcome(number, id, stateService.tryClaim(id).orElse(null), null);
                    } catch (Exception failure) {
                        return new ClaimOutcome(number, id, null, failure);
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).as("All claim Workers prepared").isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            start.countDown();
            List<ClaimOutcome> outcomes = new ArrayList<>();
            for (int worker = 0; worker < futures.size(); worker++) {
                try {
                    outcomes.add(futures.get(worker).get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                } catch (TimeoutException | ExecutionException failure) {
                    futures.get(worker).cancel(true);
                    outcomes.add(new ClaimOutcome(worker, ids.get(worker), null, failure));
                }
            }
            return outcomes;
        } finally {
            start.countDown();
            stopClaimWorkers();
        }
    }

    private void stopClaimWorkers() throws InterruptedException {
        if (claimWorkers == null) return;
        unsafeToClean = true;
        claimWorkers.shutdownNow();
        if (!claimWorkers.awaitTermination(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Claim Workers did not terminate; database cleanup prohibited");
        }
        claimWorkers = null;
        unsafeToClean = false;
    }

    private Path claimEvidence() throws Exception {
        if (claimEvidence == null) {
            Path root = Files.createDirectories(Path.of("build", "outbox-claim-review"));
            claimEvidence = Files.createTempDirectory(root, "claims-");
            Map<String, Object> metadata = new LinkedHashMap<>(jdbcTemplate.queryForMap(
                    "SELECT VERSION() AS version, @@tx_isolation AS isolation_level, @@optimizer_switch AS optimizer_switch, "
                            + "CAST(CURRENT_TIMESTAMP(6) AS CHAR) AS db_time"));
            metadata.put("javaVersion", System.getProperty("java.version"));
            metadata.put("imageId", CLAIM_DATABASE.getContainerInfo().getImageId());
            metadata.put("hikariMaximumPoolSize", dataSource.getMaximumPoolSize());
            try (var mapper = getClass().getClassLoader().getResourceAsStream("mapper/payment/PaymentOutboxMapper.xml")) {
                if (mapper == null) throw new IllegalStateException("Product Mapper resource missing");
                metadata.put("mapperSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.readAllBytes())));
            }
            writeEvidence(claimEvidence.resolve("metadata.json"), metadata);
            System.out.println("Outbox claim evidence: " + claimEvidence.toAbsolutePath());
        }
        return claimEvidence;
    }

    private void explainClaim(Path evidence, long id) throws Exception {
        Map<String, Object> parameters = Map.of("id", id, "claimToken", UUID.randomUUID().toString(),
                "leaseMicros", Math.multiplyExact(properties.getLeaseDurationMs(), 1_000), "maxAttempts", properties.getMaxAttempts());
        var statement = sqlSessionFactory.getConfiguration().getMappedStatement(PaymentOutboxMapper.class.getName() + ".tryClaim");
        var bound = statement.getBoundSql(parameters);
        Object[] values = bound.getParameterMappings().stream().map(mapping -> parameters.get(mapping.getProperty())).toArray();
        String original = bound.getSql().replaceAll("\\s+", " ").trim();
        writeEvidence(evidence.resolve("explain.json"), Map.of("sql", original,
                "bindings", values, "statementTimeoutSeconds", statement.getTimeout(),
                "plan", objectMapper.readTree(jdbcTemplate.queryForObject("EXPLAIN FORMAT=JSON " + original, String.class, values))));
    }

    private List<Map<String, Object>> claimStates() {
        return jdbcTemplate.queryForList("SELECT id,event_id,payment_id,attempt_id,status,attempt_count,claim_token,payload, "
                + "CAST(locked_until AS CHAR) AS locked_until, CAST(available_at AS CHAR) AS available_at, "
                + "CAST(updated_at AS CHAR) AS updated_at, "
                + "IF(locked_until > CURRENT_TIMESTAMP(6),1,0) AS lease_valid FROM payment_outbox ORDER BY id");
    }

    private void writeEvidence(Path path, Object value) throws Exception {
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), value);
    }

    private record ClaimOutcome(int worker, long id, PaymentOutbox claim, Throwable failure) {
        Map<String, Object> details() {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("worker", worker);
            details.put("id", id);
            details.put("claim", claim);
            if (failure != null) {
                StringWriter trace = new StringWriter();
                failure.printStackTrace(new PrintWriter(trace));
                details.put("exception", failure.toString());
                details.put("trace", trace.toString());
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    if (cause instanceof SQLException sql) {
                        details.put("sqlState", sql.getSQLState());
                        details.put("sqlErrorCode", sql.getErrorCode());
                    }
                }
            }
            return details;
        }
    }

    private PaymentOutbox reload() {
        return outboxMapper.findById(outbox.getId()).orElseThrow();
    }

    private void expireClaim() {
        jdbcTemplate.update("UPDATE payment_outbox SET locked_until = DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 1 SECOND) WHERE id = ?",
                outbox.getId());
    }

    private void makeReadyNow() {
        jdbcTemplate.update("UPDATE payment_outbox SET available_at = DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 1 SECOND) WHERE id = ?",
                outbox.getId());
    }
}
