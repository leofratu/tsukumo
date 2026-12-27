package app.tsukumo.live.core

import java.io.File
import java.io.IOException
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

internal val base = URL("https://127.0.0.1:8443")
internal val pin = "sha256/" + "A".repeat(43) + "="
internal val token = "ab".repeat(32)
internal val oldToken = "ab".repeat(32)
internal val newToken = "cd".repeat(32)
internal val cipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES"))

internal fun dir(): File = Files.createTempDirectory("core-test").toFile()

internal fun tempDir(): File = Files.createTempDirectory("core-test").toFile()

internal fun keyPair() = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

internal fun storeWith(token: String, cipher: TokenCipher): EnrollmentStore {
    val store = EnrollmentStore(tempDir(), cipher)
    store.save(base, pin, token)
    return store
}

internal fun savedStore(file: File = dir(), crypto: TokenCipher = cipher, saved: Boolean = true): EnrollmentStore {
    val store = EnrollmentStore(file, crypto)
    if (saved) store.save(base, pin, token)
    return store
}

internal fun enrollment(): EnrollmentStore {
    val directory = java.nio.file.Files.createTempDirectory("core-race").toFile()
    val store = EnrollmentStore(
        directory,
        AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES")),
    )
    val pin = CertificatePin.ofPublicKey(keyPair().public)
    store.save(URL("https://127.0.0.1:8443"), pin, "ab".repeat(32))
    return store
}

internal class ToggleLoadStore(token: String) : EnrollmentStore(
    tempDir(),
    AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES")),
) {
    @Volatile var unreadable = false
    @Volatile var failFingerprint = false
    @Volatile var nilFingerprint = false
    @Volatile var forceRevoked = false
    @Volatile var forceMissing = false
    private val fingerprint: String?

    init {
        save(URL("https://127.0.0.1:8443"), "sha256/" + "A".repeat(43) + "=", token)
        fingerprint = super.tokenFingerprint()
    }

    override fun load(): StoredEnrollment? {
        if (unreadable) throw GeneralSecurityException("keystore busy")
        if (forceMissing) return null
        val stored = super.load() ?: return null
        return if (forceRevoked) stored.copy(revoked = true, token = "") else stored
    }

    override fun tokenFingerprint(): String? {
        if (failFingerprint) throw GeneralSecurityException("keystore busy")
        if (nilFingerprint) return null
        return fingerprint
    }
}

internal class EmptyTokenStore(token: String) : EnrollmentStore(
    tempDir(),
    AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES")),
) {
    @Volatile var unreadable = false
    @Volatile var emptyToken = false

    init {
        save(URL("https://127.0.0.1:8443"), "sha256/" + "A".repeat(43) + "=", token)
    }

    override fun load(): StoredEnrollment? {
        if (unreadable) throw GeneralSecurityException("keystore busy")
        val stored = super.load() ?: return null
        return if (emptyToken) stored.copy(token = "") else stored
    }
}

internal class FlakyMarkStore(
    token: String,
    private var failures: Int,
    val directory: File = tempDir(),
) : EnrollmentStore(
    directory,
    AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES")),
) {

    init {
        save(URL("https://127.0.0.1:8443"), "sha256/" + "A".repeat(43) + "=", token)
    }

    override fun markRevoked() {
        if (failures > 0) {
            failures -= 1
            throw IOException("disk full")
        }
        super.markRevoked()
    }
}

/** Keystore ocupado a pedido: mientras `unreadable` es verdadero, la carga falla. */
internal class ToggleStore(directory: File) : EnrollmentStore(
    directory,
    AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES")),
) {
    @Volatile var unreadable = false

    override fun load(): StoredEnrollment? {
        if (unreadable) throw GeneralSecurityException("keystore busy")
        return super.load()
    }
}

internal class FlakyCipher(private var failures: Int) : TokenCipher {
    private val delegate = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES"))

    override fun encrypt(plaintext: ByteArray): ByteArray = delegate.encrypt(plaintext)

    override fun decrypt(payload: ByteArray): ByteArray {
        if (failures > 0) {
            failures -= 1
            throw GeneralSecurityException("keystore busy")
        }
        return delegate.decrypt(payload)
    }
}

internal class ThrowingCipher : TokenCipher {
    override fun encrypt(plaintext: ByteArray): ByteArray = throw GeneralSecurityException("no key")
    override fun decrypt(payload: ByteArray): ByteArray = throw GeneralSecurityException("no key")
}

internal class FakeTimer : RetryTimer {
    data class Job(val delay: Long, val action: () -> Unit)

    val jobs = mutableListOf<Job>()
    var cancelled = 0

    override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
        val job = Job(delayMillis, action)
        jobs += job
        return {
            jobs.remove(job)
            cancelled += 1
        }
    }

    fun runNext() {
        jobs.removeAt(0).action()
    }

    fun drain() {
        while (jobs.isNotEmpty()) runNext()
    }
}

internal class RecordingTimer : RetryTimer {
    val jobs = mutableListOf<() -> Unit>()
    val delays = mutableListOf<Long>()
    override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
        delays += delayMillis
        jobs += action
        return { jobs.remove(action) }
    }
    fun runNext() { jobs.removeAt(0).invoke() }
}

/** Retiene la lectura de la primera línea hasta que la prueba suelta el cliente. */
internal fun parkedReadClient(listener: LiveEventsClient.Listener): LiveEventsClient {
    val closed = AtomicBoolean(false)
    val monitor = Object()
    fun wake() {
        synchronized(monitor) {
            closed.set(true)
            monitor.notifyAll()
        }
    }
    return LiveEventsClient(
        connect = {
            object : LineSource {
                override fun readLine(): String? {
                    synchronized(monitor) {
                        while (!closed.get()) monitor.wait()
                    }
                    return null
                }

                override fun close() = wake()
            }
        },
        cancel = { wake() },
        sleep = {
            synchronized(monitor) {
                while (!closed.get()) monitor.wait()
            }
        },
        listener = listener,
    )
}

internal fun parkedClient(listener: LiveEventsClient.Listener): LiveEventsClient {
    val closed = AtomicBoolean(false)
    val monitor = Object()
    fun wake() {
        synchronized(monitor) {
            closed.set(true)
            monitor.notifyAll()
        }
    }
    return LiveEventsClient(
        // Retiene la conexión hasta soltarla: así la fase se queda en
        // RECONNECTING y una prueba no compite con el hilo SSE que la
        // pasaría a CONNECTED.
        connect = {
            synchronized(monitor) {
                while (!closed.get()) monitor.wait()
            }
            object : LineSource {
                override fun readLine(): String? = null
                override fun close() = wake()
            }
        },
        cancel = { wake() },
        sleep = {
            synchronized(monitor) {
                while (!closed.get()) monitor.wait()
            }
        },
        listener = listener,
    )
}

internal fun startCountingCoordinator(
    store: EnrollmentStore,
    starts: AtomicInteger,
    probe: (URL, String, String) -> Int = { _, _, _ -> 200 },
    info: (String) -> Unit = {},
    erase: () -> Unit,
): CoreCoordinator = CoreCoordinator(
    store = store,
    erase = erase,
    openClient = { _, listener ->
        starts.incrementAndGet()
        parkedReadClient(listener)
    },
    checkHealth = { _, _ -> },
    probeEvents = probe,
    onPhase = {},
    onInfo = info,
)

internal fun coordinator(
    store: EnrollmentStore,
    timer: RetryTimer = FakeTimer(),
    errors: MutableList<String> = mutableListOf(),
    onPhase: (CorePhase) -> Unit = {},
    onEnrollmentChanged: () -> Unit = {},
): CoreCoordinator = CoreCoordinator(
    store = store,
    erase = { store.delete() },
    openClient = { _, listener -> parkedClient(listener) },
    checkHealth = { _, _ -> },
    probeEvents = { _, _, _ -> 200 },
    onPhase = onPhase,
    onError = { message, _ -> errors += message },
    retryTimer = timer,
    onEnrollmentChanged = onEnrollmentChanged,
)

internal fun unconnectedCoordinator(
    store: EnrollmentStore,
    timer: RetryTimer = RecordingTimer(),
    erase: () -> Unit = { store.delete() },
    open: (StoredEnrollment, LiveEventsClient.Listener) -> LiveEventsClient = { _, listener ->
        LiveEventsClient(
            connect = { throw IllegalStateException("unexpected connect") },
            listener = listener,
        )
    },
    check: (URL, String) -> Unit = { _, _ -> },
    probe: (URL, String, String) -> Int = { _, _, _ -> 200 },
    phases: MutableList<CorePhase> = mutableListOf(),
    infos: MutableList<String> = mutableListOf(),
    errors: MutableList<String> = mutableListOf(),
    events: MutableList<SseEvent> = mutableListOf(),
) = CoreCoordinator(
    store = store,
    erase = erase,
    openClient = open,
    checkHealth = check,
    probeEvents = probe,
    onPhase = { phases += it },
    onInfo = { infos += it },
    onError = { message, _ -> errors += message },
    onLiveEvent = { events += it },
    retryTimer = timer,
)

internal fun awaitQuiet() {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
    while (System.nanoTime() < deadline) {
        val alive = Thread.getAllStackTraces().keys.any { thread ->
            thread.isAlive &&
                thread.name in setOf("core-events", "core-stop", "core-cache")
        }
        if (!alive) return
        Thread.sleep(10)
    }
    throw AssertionError("core thread still running")
}

internal fun awaitBlocked(thread: Thread): Boolean {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
    while (System.nanoTime() < deadline) {
        when (thread.state) {
            Thread.State.BLOCKED, Thread.State.WAITING -> return true
            Thread.State.TERMINATED -> return false
            else -> Thread.sleep(5)
        }
    }
    return false
}

internal fun eof(after: () -> Unit = {}): LineSource = object : LineSource {
    override fun readLine(): String? {
        after()
        return null
    }

    override fun close() = Unit
}

internal fun scripted(
    lines: List<String>,
    failAfter: Boolean = false,
    after: () -> Unit = {},
): LineSource = object : LineSource {
    private val pending = ArrayDeque(lines)
    override fun readLine(): String? {
        if (pending.isEmpty()) {
            after()
            if (failAfter) throw IOException("drop")
            return null
        }
        return pending.removeFirst()
    }

    override fun close() = Unit
}

internal fun urlFor(connection: URLConnection): URL = URL(
    null,
    "https://127.0.0.1:1/v1/probe",
    object : URLStreamHandler() {
        override fun openConnection(url: URL): URLConnection = connection
    },
)

internal fun urlForDummy(): URL = URL("https://127.0.0.1:1/")
