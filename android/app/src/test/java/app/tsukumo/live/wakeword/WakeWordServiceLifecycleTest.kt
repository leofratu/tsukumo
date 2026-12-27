package app.tsukumo.live.wakeword

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import app.tsukumo.live.BuildConfig
import app.tsukumo.live.ListeningNotifications
import app.tsukumo.live.R
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import org.mockito.Mockito

class WakeWordServiceLifecycleTest : WakeWordServiceTestBase() {
    private fun companionContext(
        h: WakeWordServiceHarness,
        granted: Boolean,
    ): Context {
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.isDeviceProtectedStorage).thenReturn(true)
        Mockito.`when`(context.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
            .thenReturn(h.prefs)
        Mockito.`when`(context.getSystemService(Context.NOTIFICATION_SERVICE))
            .thenReturn(h.notificationManager)
        Mockito.`when`(context.getSystemService(NotificationManager::class.java))
            .thenReturn(h.notificationManager)
        Mockito.`when`(context.getString(Mockito.anyInt())).thenAnswer { h.resourceText(it.getArgument(0)) }
        Mockito.`when`(context.checkSelfPermission(Mockito.anyString())).thenAnswer {
            if (granted) android.content.pm.PackageManager.PERMISSION_GRANTED
            else android.content.pm.PackageManager.PERMISSION_DENIED
        }
        return context
    }

    @Test
    fun `onCreate registers channel listeners and receivers and onDestroy removes them`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            assertEquals(1, h.createdChannels.size)
            assertEquals(1, h.prefs.registeredListeners.size)
            if (BuildConfig.DEBUG) {
                assertEquals(2, h.receivers.size)
            } else {
                assertTrue(h.receivers.isEmpty())
            }
            val pruneTask = h.handlerDelayed.first { it.first == 0L && it.second !in h.handlerPosted }.second
            h.destroy()
            assertTrue(h.notifications.isEmpty())
            assertTrue(h.cancelledIds.contains(42))
            assertTrue(h.prefs.registeredListeners.isEmpty())
            assertTrue(h.handlerRemoved.any { it === pruneTask })
            if (BuildConfig.DEBUG) {
                assertEquals(2, h.unregistered.size)
            } else {
                assertTrue(h.unregistered.isEmpty())
            }
        }
    }

    @Test
    fun `core link acquire failure during onCreate is logged and listening still works`() {
        WakeWordServiceHarness().use { h ->
            val attempts = AtomicInteger(0)
            h.installCoreLink(
                loader = { enrolled() },
                openClient = {
                    attempts.incrementAndGet()
                    throw IllegalStateException("stream no disponible")
                },
            )
            h.create()
            assertEquals(1, attempts.get())
            h.start()
            awaitUntil("sesion activa pese a core") {
                ListeningStatus.isRunning && h.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            assertEquals(1, h.recordControls.size)
            val warning = h.notifications.any { it.text == h.resourceText(R.string.core_missing_notice) }
            assertFalse(warning)
        }
    }

    @Test
    fun `onDestroy keeps tearing down when unregistering and cancelling throw`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                ListeningStatus.isRunning && h.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            val record = h.recordControls.single()
            h.unregisterReceiverError = RuntimeException("receiver")
            h.systemServiceError = RuntimeException("manager")
            h.destroy()
            awaitUntil("hilo de audio termina") {
                Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "wake-word" }
            }
            assertEquals(1, record.releaseCalls.get())
            assertFalse(ListeningStatus.isRunning)
            assertTrue(h.prefs.registeredListeners.isEmpty())
        }
    }

    @Test
    fun `onDestroy cancels a pending restart wait and removes its callback`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.create()
            h.command(null)
            assertTrue(ListeningStatus.restartPending)
            assertEquals(1, h.delayedFor(1_000L).size)
            h.destroy()
            assertFalse(ListeningStatus.restartPending)
            assertEquals(0, h.delayedFor(1_000L).size)
        }
    }

    @Test
    fun `daily prune uses the file executor and its rejection after destroy is swallowed`() {
        WakeWordServiceHarness().use { h ->
            val dir = java.nio.file.Files.createTempDirectory("wws-prune").toFile()
            h.filesDirOverride = dir
            val nearMiss = java.io.File(dir, "near-misses").apply { mkdirs() }
            val old = java.io.File(nearMiss, "near-1-0.100.wav").apply { writeBytes(ByteArray(10)) }
            val tmp = java.io.File(nearMiss, "near-2-0.100.wav.tmp").apply { writeBytes(ByteArray(4)) }
            try {
                h.create()
                val prune = h.handlerDelayed.first { it.first == 0L }.second
                if (BuildConfig.DEBUG) {
                    prune.run()
                    awaitUntil("poda diaria borra temporales y viejos") {
                        !tmp.exists() && !old.exists()
                    }
                } else {
                    prune.run()
                }
                h.destroy()
                prune.run()
                if (BuildConfig.DEBUG) {
                    assertFalse(tmp.exists())
                    assertFalse(old.exists())
                } else {
                    assertTrue(tmp.exists())
                    assertTrue(old.exists())
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `core phase listener refreshes the listening notification off main`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                ListeningStatus.isRunning && h.recordControls.singleOrNull()?.startCalls?.get() == 1 &&
                    h.coreClients.listeners.isNotEmpty()
            }
            awaitUntil("hilo de estado termina") {
                Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "core-state" }
            }
            h.handlerPosted.clear()
            h.notifyCalls.clear()
            h.coreClients.listeners.single().onConnected()
            awaitUntil("refresco encolado") {
                h.handlerPosted.isNotEmpty() &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "core-state"
                    }
            }
            h.runPosted()
            awaitUntil("notificacion refrescada") {
                h.notifyCalls.any { it.first == 42 }
            }
            assertEquals(42, h.notifyCalls.last().first)
            assertEquals(
                h.resourceText(R.string.notification_text),
                h.notifications.last().text,
            )
        }
    }

    @Test
    fun `core phase refresh is skipped when destroyed or not in foreground`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            h.create()
            awaitUntil("listener sse instalado") { h.coreClients.listeners.isNotEmpty() }
            awaitUntil("hilo de estado termina") {
                Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "core-state" }
            }
            val pending = h.handlerPosted.toList()
            h.handlerPosted.clear()
            h.notifyCalls.clear()
            pending.forEach { it.run() }
            assertTrue(h.notifyCalls.isEmpty())

            h.start()
            awaitUntil("sesion activa") { ListeningStatus.isRunning }
            h.coreClients.listeners.single().onConnected()
            awaitUntil("refresco encolado") {
                h.handlerPosted.isNotEmpty() &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "core-state"
                    }
            }
            val afterDestroy = h.handlerPosted.toList()
            h.handlerPosted.clear()
            h.destroy()
            h.notifyCalls.clear()
            afterDestroy.forEach { it.run() }
            assertTrue(h.notifyCalls.isEmpty())
        }
    }

    @Test
    fun `notification refresh failure is swallowed`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                ListeningStatus.isRunning && h.coreClients.listeners.isNotEmpty()
            }
            awaitUntil("hilo de estado termina") {
                Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "core-state" }
            }
            h.notificationNotifyError = RuntimeException("sin permiso")
            h.notifyCalls.clear()
            h.coreClients.listeners.single().onConnected()
            awaitUntil("refresco encolado") {
                h.handlerPosted.isNotEmpty() &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "core-state"
                    }
            }
            h.runPosted()
            assertTrue(h.notifyCalls.isEmpty())
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `companion start reports missing permission and posts the app notice`() {
        WakeWordServiceHarness().use { h ->
            val context = companionContext(h, granted = false)
            val result = WakeWordService.start(context)
            assertEquals(app.tsukumo.live.ListenStart.MIC_MISSING, result)
            assertTrue(h.notifyCalls.any { it.first == 43 })
            assertTrue(h.notifications.any { it.text == h.resourceText(R.string.notification_permission_missing) })
        }
    }

    @Test
    fun `companion start survives a failing permission notice`() {
        WakeWordServiceHarness().use { h ->
            val context = companionContext(h, granted = false)
            h.notificationChannelError = RuntimeException("canal")
            val result = WakeWordService.start(context)
            assertEquals(app.tsukumo.live.ListenStart.MIC_MISSING, result)
            assertTrue(h.notifyCalls.isEmpty())
        }
    }

    @Test
    fun `companion start foregrounds the service or reports denial`() {
        WakeWordServiceHarness().use { h ->
            val context = companionContext(h, granted = true)
            val started = mutableListOf<android.content.Intent>()
            Mockito.doAnswer { inv ->
                started += inv.getArgument<android.content.Intent>(0)
                null
            }.`when`(context).startForegroundService(Mockito.any())
            assertEquals(app.tsukumo.live.ListenStart.STARTED, WakeWordService.start(context))
            assertEquals(1, started.size)
            assertEquals(null, h.intents.of(started.single()).action)

            val deniedContext = companionContext(h, granted = true)
            Mockito.doAnswer { throw RuntimeException("denegado") }
                .`when`(deniedContext).startForegroundService(Mockito.any())
            assertEquals(
                app.tsukumo.live.ListenStart.DENIED,
                WakeWordService.start(deniedContext),
            )
        }
    }

    @Test
    fun `companion stop and close live send the service actions`() {
        WakeWordServiceHarness().use { h ->
            val context = companionContext(h, granted = true)
            val sent = mutableListOf<android.content.Intent>()
            Mockito.doAnswer { inv ->
                sent += inv.getArgument<android.content.Intent>(0)
                null
            }.`when`(context).startService(Mockito.any())
            WakeWordService.stop(context)
            WakeWordService.closeLiveSession(context)
            assertEquals(
                listOf(WakeWordService.ACTION_STOP, WakeWordService.ACTION_CLOSE_LIVE),
                sent.map { h.intents.of(it).action },
            )
        }
    }

    @Test
    fun `the channel is low importance and every notice keeps its own immutable pending intent`() {
        WakeWordServiceHarness().use { h ->
            val expectedFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            fun assertPending(kind: String, requestCode: Int, pendingIntent: PendingIntent?) {
                val record = requireNotNull(h.recordOf(pendingIntent))
                assertEquals(kind, record.kind)
                assertEquals(requestCode, record.requestCode)
                assertEquals(expectedFlags, record.flags)
            }
            h.create()
            h.start()
            val listening = h.notifications.last()
            assertPending("activity", 0, listening.contentIntent)
            assertPending("service", 1, h.actionIntents[listening.actions.single()])

            ListeningNotifications.stopped(companionContext(h, granted = true))

            assertPending("broadcast", 2, h.notifications.last().contentIntent)
            assertTrue(h.channelImportances.isNotEmpty())
            assertTrue(h.channelImportances.all { it == NotificationManager.IMPORTANCE_LOW })
        }
    }

    @Test
    fun `companion notices use their channel and stopped notification ids`() {
        WakeWordServiceHarness().use { h ->
            val context = companionContext(h, granted = true)
            ListeningNotifications.stopped(context)
            assertNotNull(h.notifications.last())
            assertEquals(h.resourceText(R.string.notification_stopped), h.notifications.last().text)
            assertEquals(true, h.notifications.last().autoCancel)
            assertEquals(false, h.notifications.last().ongoing)
            assertEquals(43, h.notifyCalls.last().first)

            ListeningNotifications.permissionNeeded(context)
            assertEquals(
                h.resourceText(R.string.notification_permission_missing),
                h.notifications.last().text,
            )
            assertEquals(true, h.notifications.last().autoCancel)
            assertEquals(false, h.notifications.last().ongoing)
            assertNotNull(h.notifications.last().contentIntent)
        }
    }

    @Test
    fun `duplicate onCreate registration guards do not register receivers twice`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.create()
            if (BuildConfig.DEBUG) {
                assertEquals(2, h.receivers.size)
            } else {
                assertTrue(h.receivers.isEmpty())
            }
            h.service.onDestroy()
            assertFalse(ListeningStatus.isRunning)
        }
    }


    @Test
    fun `refresh notification cancels the published notification when the service stops during notify`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            h.create()
            h.start()
            awaitUntil("sesion activa con listener") {
                ListeningStatus.isRunning && h.coreClients.listeners.isNotEmpty()
            }
            awaitUntil("hilo de estado termina") {
                Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "core-state" }
            }
            h.notifyCalls.clear()
            h.cancelledIds.clear()
            h.coreClients.listeners.single().onConnected()
            awaitUntil("refresco encolado") {
                h.handlerPosted.isNotEmpty() &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "core-state"
                    }
            }
            h.onNotificationNotify = { h.destroy() }
            h.runPosted()
            assertEquals(2, h.cancelledIds.count { it == 42 })
            assertEquals(1, h.notifyCalls.count { it.first == 42 })
        }
    }
}
