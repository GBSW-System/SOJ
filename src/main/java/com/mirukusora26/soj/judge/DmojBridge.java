package com.mirukusora26.soj.judge;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

@Component
@DependsOnDatabaseInitialization
@ConditionalOnProperty(name = "soj.judge.enabled", havingValue = "true")
public class DmojBridge implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(DmojBridge.class);
    private static final Pattern WORKER_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern PROBLEM_CODE = Pattern.compile("(?:soj|exam)[1-9][0-9]{0,18}r[1-9][0-9]{0,9}");
    private static final Pattern LANGUAGE = Pattern.compile("[A-Z][A-Z0-9]{0,15}");
    private static final long PING_INTERVAL = TimeUnit.SECONDS.toNanos(10);
    private static final long PONG_TIMEOUT = TimeUnit.SECONDS.toNanos(30);
    private static final long ACK_TIMEOUT = TimeUnit.SECONDS.toNanos(20);
    private static final long CLAIM_INTERVAL = TimeUnit.MILLISECONDS.toNanos(500);
    private static final int MAX_CONNECTIONS = 8;
    private static final JsonNode WORK_SIGNAL = MissingNode.getInstance();

    private final JudgeQueue queue;
    private final ObjectMapper mapper;
    private final InetAddress bindAddress;
    private final int port;
    private final String workerId;
    private final byte[] key;
    private final SSLContext tls;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Socket> activeWorker = new AtomicReference<>();
    private final AtomicReference<Session> activeSession = new AtomicReference<>();

    private volatile boolean running;
    private volatile Set<String> onlineLanguages = Set.of();
    private ServerSocket listener;
    private ExecutorService sessions;
    private ScheduledExecutorService maintenance;

    public DmojBridge(JudgeQueue queue, ObjectMapper mapper,
                      @Value("${soj.judge.bind-address:127.0.0.1}") String bindAddress,
                      @Value("${soj.judge.port:9999}") int port,
                      @Value("${soj.judge.id:soj-local}") String workerId,
                      @Value("${soj.judge.key:}") String key,
                      @Value("${soj.judge.tls-key-store:}") String keyStore,
                      @Value("${soj.judge.tls-key-store-password:}") String keyStorePassword)
            throws IOException, GeneralSecurityException {
        this.queue = queue;
        this.mapper = mapper;
        this.bindAddress = InetAddress.getByName(bindAddress);
        this.port = port;
        this.workerId = workerId;
        this.key = key.getBytes(StandardCharsets.UTF_8);
        if (!WORKER_ID.matcher(workerId).matches() || key.isBlank() || this.key.length < 32 || this.key.length > 512
                || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Configure the DMOJ worker ID, port, and a 32–512 byte key");
        }
        this.tls = keyStore.isBlank() ? null : loadTls(Path.of(keyStore), keyStorePassword.toCharArray());
        if (tls == null && !this.bindAddress.isLoopbackAddress()) {
            throw new IllegalArgumentException("DMOJ bridge requires TLS for a non-loopback bind address");
        }
    }

    private static SSLContext loadTls(Path path, char[] password) throws IOException, GeneralSecurityException {
        try (var input = Files.newInputStream(path)) {
            var store = KeyStore.getInstance("PKCS12");
            store.load(input, password);
            var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(store, password);
            var context = SSLContext.getInstance("TLS");
            context.init(keyManagers.getKeyManagers(), null, null);
            return context;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        try {
            listener = tls == null ? new ServerSocket() : tls.getServerSocketFactory().createServerSocket();
            if (listener instanceof SSLServerSocket secure) {
                secure.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
            }
            listener.bind(new InetSocketAddress(bindAddress, port), MAX_CONNECTIONS);
        } catch (IOException e) {
            close(listener);
            throw new IllegalStateException("DMOJ bridge could not listen on the configured address", e);
        }
        running = true;
        sessions = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("soj-dmoj-connection-", 0).factory());
        maintenance = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("soj-dmoj-recovery").factory());
        maintenance.scheduleWithFixedDelay(this::recoverExpired, 0, 5, TimeUnit.SECONDS);
        ServerSocket socket = listener;
        Thread.ofVirtual().name("soj-dmoj-accept").start(() -> accept(socket));
        log.info("DMOJ bridge listening on {}:{} (TLS: {})", bindAddress.getHostAddress(), port, tls != null);
    }

    private void recoverExpired() {
        try {
            queue.recoverExpired();
        } catch (RuntimeException e) {
            log.warn("DMOJ lease recovery failed ({})", e.getClass().getSimpleName());
        }
    }

    private void accept(ServerSocket listener) {
        while (running && !listener.isClosed()) {
            try {
                Socket socket = listener.accept();
                if (sockets.size() >= MAX_CONNECTIONS || !running) {
                    close(socket);
                    continue;
                }
                sockets.add(socket);
                try {
                    sessions.execute(() -> serve(socket));
                } catch (RejectedExecutionException e) {
                    sockets.remove(socket);
                    close(socket);
                }
            } catch (IOException e) {
                if (running && !listener.isClosed()) {
                    log.error("DMOJ listener failed ({})", e.getClass().getSimpleName());
                    close(listener);
                }
            }
        }
    }

    private void serve(Socket socket) {
        try (socket) {
            socket.setSoTimeout(5000);
            socket.setKeepAlive(true);
            var protocol = new DmojProtocol(socket, mapper);
            JsonNode hello = protocol.receive();
            if (!authenticated(hello) || !activeWorker.compareAndSet(null, socket)) {
                return;
            }
            Set<String> problems = advertisedProblems(hello.path("problems"));
            Set<String> languages = advertisedLanguages(hello.path("executors"));
            protocol.send(Map.of("name", "handshake-success"));
            socket.setSoTimeout(0);
            onlineLanguages = languages;
            log.info("DMOJ worker {} connected, with {} problem revisions and {} executors",
                    workerId, problems.size(), languages.size());
            var session = new Session(protocol, problems, languages);
            activeSession.set(session);
            try {
                session.run();
            } finally {
                activeSession.compareAndSet(session, null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            // JSON errors and SQL details can contain judge credentials or submission data.
            if (running && activeWorker.get() == socket) {
                log.warn("DMOJ worker {} connection ended ({})", workerId, e.getClass().getSimpleName());
            }
        } finally {
            if (activeWorker.get() == socket) {
                onlineLanguages = Set.of();
                activeWorker.compareAndSet(socket, null);
            }
            sockets.remove(socket);
        }
    }

    public List<String> onlineLanguages() {
        return onlineLanguages.stream().sorted().toList();
    }

    @TransactionalEventListener
    void wakeForAvailableWork(JudgeWorkAvailable work) {
        var session = activeSession.get();
        if (session != null) {
            session.signalMatchingWork(work);
        }
    }

    private boolean authenticated(JsonNode hello) {
        if (!"handshake".equals(hello.path("name").stringValue())
                || !workerId.equals(hello.path("id").asString("")) || !hello.path("key").isString()) {
            return false;
        }
        String provided = hello.path("key").stringValue();
        return provided.length() <= 512 && MessageDigest.isEqual(key, provided.getBytes(StandardCharsets.UTF_8));
    }

    private static Set<String> advertisedProblems(JsonNode advertised) throws IOException {
        if (!advertised.isArray() || advertised.size() > 10_000) {
            throw new IOException("Invalid DMOJ problem inventory");
        }
        Set<String> problems = new HashSet<>();
        for (JsonNode item : advertised) {
            if (!item.isArray() || item.size() != 2 || !item.get(0).isString() || !item.get(1).isNumber()) {
                throw new IOException("Invalid DMOJ problem entry");
            }
            String code = item.get(0).stringValue();
            if (PROBLEM_CODE.matcher(code).matches()) {
                problems.add(code);
            }
        }
        return Set.copyOf(problems);
    }

    private static Set<String> advertisedLanguages(JsonNode advertised) throws IOException {
        if (!advertised.isObject() || advertised.size() > 256) {
            throw new IOException("Invalid DMOJ executor inventory");
        }
        Set<String> languages = new HashSet<>();
        for (String code : advertised.propertyNames()) {
            if (LANGUAGE.matcher(code).matches() && advertised.path(code).isArray()) {
                languages.add(code);
            }
        }
        return Set.copyOf(languages);
    }

    private final class Session {
        private final DmojProtocol protocol;
        private final Set<String> languages;
        private final ArrayBlockingQueue<JsonNode> packets = new ArrayBlockingQueue<>(8);
        private final AtomicBoolean workSignaled = new AtomicBoolean();
        private volatile Set<String> problems;
        private JudgeQueue.Job job;
        private DmojResults results;
        private String compileLog;
        private boolean acknowledged;
        private boolean grading;
        private long lastPong = System.nanoTime();
        private long nextPing = lastPong;
        private long nextClaim = lastPong;
        private long nextRenew;
        private long ackDeadline;
        private long gradingDeadline;
        private boolean claimBackoff;

        private Session(DmojProtocol protocol, Set<String> problems, Set<String> languages) {
            this.protocol = protocol;
            this.problems = problems;
            this.languages = languages;
        }

        private void run() throws IOException, InterruptedException {
            var readerEnded = new AtomicBoolean();
            signalWork();
            Thread reader = Thread.ofVirtual().name("soj-dmoj-reader").start(() -> read(readerEnded));
            try {
                while (running) {
                    JsonNode packet = packets.poll(250, TimeUnit.MILLISECONDS);
                    if (packet != null && packet != WORK_SIGNAL) {
                        onPacket(packet);
                    }
                    if (readerEnded.get()) {
                        if (packets.isEmpty()) {
                            return;
                        }
                        continue;
                    }
                    if (workSignaled.getAndSet(false)) {
                        requestClaim();
                    }
                    tick();
                }
            } finally {
                reader.interrupt();
                if (job != null) {
                    try {
                        queue.retry(job, workerId);
                    } catch (RuntimeException e) {
                        log.warn("DMOJ attempt {} will be recovered after its lease expires", job.id());
                    }
                }
            }
        }

        private void signalWork() {
            if (workSignaled.compareAndSet(false, true)) {
                // A full queue already wakes the session. The flag still records the pending claim.
                packets.offer(WORK_SIGNAL);
            }
        }

        private void signalMatchingWork(JudgeWorkAvailable work) {
            if (work.isSupportedBy(problems, languages)) {
                signalWork();
            }
        }

        private void requestClaim() {
            if (!claimBackoff) {
                nextClaim = System.nanoTime();
            }
        }

        private void read(AtomicBoolean readerEnded) {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    packets.put(protocol.receive());
                }
            } catch (IOException ignored) {
                // The session drains fully received packets before recovering any active attempt.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                readerEnded.set(true);
            }
        }

        private void tick() throws IOException {
            long now = System.nanoTime();
            if (now - lastPong >= PONG_TIMEOUT) {
                throw new IOException("DMOJ heartbeat expired");
            }
            if (now - nextPing >= 0) {
                protocol.send(Map.of("name", "ping", "when", System.currentTimeMillis() / 1000.0));
                nextPing = now + PING_INTERVAL;
            }
            if (job != null) {
                if ((!acknowledged && now - ackDeadline >= 0) || now - gradingDeadline >= 0) {
                    throw new IOException("DMOJ attempt exceeded its deadline");
                }
                if (now - nextRenew >= 0) {
                    if (!queue.renew(job, workerId)) {
                        throw new IOException("DMOJ attempt lost its lease");
                    }
                    nextRenew = now + PING_INTERVAL;
                }
            } else if (now - nextClaim >= 0) {
                nextClaim = now + CLAIM_INTERVAL;
                try {
                    job = queue.claim(workerId, problems, languages).orElse(null);
                    claimBackoff = false;
                } catch (DataAccessException e) {
                    claimBackoff = true;
                    nextClaim = now + PING_INTERVAL;
                    log.warn("DMOJ queue claim could not reach PostgreSQL ({})", e.getClass().getSimpleName());
                }
                if (job != null) {
                    dispatch(now);
                }
            }
        }

        private void dispatch(long now) throws IOException {
            if (job.caseNumbers().isEmpty()) {
                queue.retry(job, workerId);
                job = null;
                return;
            }
            results = new DmojResults(job.caseNumbers());
            compileLog = null;
            grading = false;
            acknowledged = false;
            ackDeadline = now + ACK_TIMEOUT;
            long budgetMs = 90_000L + Math.min(TimeUnit.HOURS.toMillis(4),
                    4L * job.caseNumbers().size() * job.timeLimitMs());
            gradingDeadline = now + TimeUnit.MILLISECONDS.toNanos(budgetMs);
            nextRenew = now + PING_INTERVAL;
            protocol.send(Map.of("name", "submission-request", "submission-id", job.id(), "problem-id", job.code(),
                    "language", job.language(), "source", job.source(), "time-limit", job.timeLimitMs() / 1000.0,
                    "memory-limit", job.memoryLimitKib(), "short-circuit", false,
                    "meta", Map.of("pretests-only", false, "in-contest", job.exam() ? 1 : 0, "attempt-no", job.attemptNo())));
        }

        private void onPacket(JsonNode packet) throws IOException {
            String type = packet.path("name").stringValue();
            if (type.equals("ping-response")) {
                lastPong = System.nanoTime();
                return;
            }
            if (type.equals("supported-problems")) {
                var advertised = advertisedProblems(packet.path("problems"));
                if (!problems.equals(advertised)) {
                    problems = advertised;
                    requestClaim();
                }
                return;
            }
            JsonNode id = packet.path("submission-id");
            if (job == null || !id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() != job.id()) {
                throw new IOException("Unexpected DMOJ attempt ID");
            }
            if (type.equals("submission-acknowledged")) {
                acknowledged = true;
                return;
            }
            if (!acknowledged) {
                throw new IOException("DMOJ sent an event before acknowledging the attempt");
            }
            switch (type) {
                case "grading-begin" -> grading = true;
                case "test-case-status" -> {
                    requireGrading();
                    results.append(packet.path("cases"));
                }
                case "grading-end" -> {
                    requireGrading();
                    DmojResults.Summary summary = results.summarize();
                    queue.finish(job, workerId, summary.verdict(), summary.timeMs(), summary.memoryKib(),
                            compileLog, summary.cases());
                    job = null;
                }
                case "compile-message" -> compileLog = DmojResults.compileDiagnostic(packet.path("log"));
                case "compile-error" -> {
                    queue.finish(job, workerId, "CE", null, null, DmojResults.compileDiagnostic(packet.path("log")), List.of());
                    job = null;
                }
                case "internal-error", "submission-terminated" -> {
                    queue.retry(job, workerId);
                    job = null;
                }
                default -> throw new IOException("Unexpected DMOJ grading event");
            }
            if (job == null) {
                requestClaim();
            }
        }

        private void requireGrading() throws IOException {
            if (!grading) {
                throw new IOException("DMOJ reported cases before grading began");
            }
        }
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        close(listener);
        sockets.forEach(DmojBridge::close);
        maintenance.shutdownNow();
        sessions.shutdown();
        try {
            if (!sessions.awaitTermination(5, TimeUnit.SECONDS)) {
                sessions.shutdownNow();
            }
        } catch (InterruptedException e) {
            sessions.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private static void close(Closeable resource) {
        if (resource != null) {
            try {
                resource.close();
            } catch (IOException ignored) {
                // The connection is already shutting down.
            }
        }
    }
}
