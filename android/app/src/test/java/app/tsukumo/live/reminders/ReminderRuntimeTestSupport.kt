package app.tsukumo.live.reminders

import app.tsukumo.live.core.EnrollmentStore
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.TokenCipher
import java.nio.file.Files

internal object ReminderRuntimeTestSupport {
    val fixture: RuntimeFixture by lazy {
        val created = RuntimeFixture()
        try {
            created.reset()
            created.ensureCreated()
        } finally {
            created.closeSetupScopes()
        }
        created
    }

    fun reset() {
        fixture.reset()
    }

    fun setExecutorFailure(fail: Boolean) {
        fixture.engineExecutor.autoRun = true
        fixture.engineExecutor.failExecute = fail
    }

    fun clearServiceEvents() {
        fixture.engineExecutorEvents.clear()
    }

    fun serviceEvents(): List<String> = fixture.engineExecutorEvents.toList()

    fun runtime(): ReminderRuntime = fixture.runtime

    fun engineMock(): ReminderEngine = fixture.engine

    fun syncMock(): ReminderSync = fixture.sync

    fun setVisibleAlerts(alerts: List<ActiveAlert>) {
        fixture.visible = alerts
        fixture.engineExecutor.autoRun = true
    }

    fun conversationActive(): () -> Boolean = fixture.conversationActive

    fun syncEnrollment(): () -> StoredEnrollment? = fixture.syncEnrollment

    fun syncIsListening(): () -> Boolean = fixture.syncIsListening

    fun registeredCallbacks(): Int = fixture.registered.get()

    fun drainCalls(): Int = fixture.drainCount.get()

    fun pollCalls(): Int = fixture.pollCount.get()
}

internal fun enrolledSnapshot(token: String = "ab".repeat(32)): EnrollmentStore {
    val dir = Files.createTempDirectory("reminder-bridge-store").toFile()
    val cipher = object : TokenCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.copyOf()
        override fun decrypt(payload: ByteArray): ByteArray = payload.copyOf()
    }
    return object : EnrollmentStore(dir, cipher) {
        override fun load(): StoredEnrollment = StoredEnrollment(
            baseUrl = java.net.URL("https://127.0.0.1:8443"),
            pin = "sha256/" + "A".repeat(43) + "=",
            token = token,
            revoked = false,
        )
    }
}
