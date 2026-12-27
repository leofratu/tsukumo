package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AssistantSetupTest {
    @Test
    fun `the assistant starts the wake word only when it was requested and the mic is free`() {
        assertTrue(
            AssistantListen.shouldStart(
                requested = true,
                micGranted = true,
                alreadyRunning = false,
            ),
        )
        assertFalse(
            AssistantListen.shouldStart(
                requested = false,
                micGranted = true,
                alreadyRunning = false,
            ),
        )
        assertFalse(
            AssistantListen.shouldStart(
                requested = true,
                micGranted = false,
                alreadyRunning = false,
            ),
        )
        assertFalse(
            AssistantListen.shouldStart(
                requested = true,
                micGranted = true,
                alreadyRunning = true,
            ),
        )
    }

    @Test
    fun `an available role is the only source of truth`() {
        val ours = "app.tsukumo.live"
        assertTrue(
            AssistantRole.isThisApp(
                roleAvailable = true,
                roleHeld = true,
                voiceInteractionSetting = null,
                packageName = ours,
            ),
        )
        assertFalse(
            AssistantRole.isThisApp(
                roleAvailable = true,
                roleHeld = false,
                voiceInteractionSetting = "$ours/$ours.AssistantVoiceInteractionService",
                packageName = ours,
            ),
        )
    }

    @Test
    fun `without the role the secure setting names the holder`() {
        val ours = "app.tsukumo.live"
        assertTrue(
            AssistantRole.isThisApp(
                roleAvailable = false,
                roleHeld = false,
                voiceInteractionSetting = "$ours/$ours.AssistantVoiceInteractionService",
                packageName = ours,
            ),
        )
        assertFalse(
            AssistantRole.isThisApp(
                roleAvailable = false,
                roleHeld = true,
                voiceInteractionSetting = "com.google.android.googlequicksearchbox/com.google.android.voiceinteraction.GsaVoiceInteractionService",
                packageName = ours,
            ),
        )
        assertFalse(
            AssistantRole.isThisApp(
                roleAvailable = false,
                roleHeld = false,
                voiceInteractionSetting = null,
                packageName = ours,
            ),
        )
        assertFalse(
            AssistantRole.isThisApp(
                roleAvailable = false,
                roleHeld = false,
                voiceInteractionSetting = "  ",
                packageName = ours,
            ),
        )
    }

    @Test
    fun `every assistant screen maps to its documented fallback`() {
        assertEquals(AssistantScreen.VOICE_INPUT, AssistantScreens.afterFailure(AssistantScreen.MANAGE_DEFAULT_APP))
        assertEquals(AssistantScreen.DEFAULT_APPS, AssistantScreens.afterFailure(AssistantScreen.VOICE_INPUT))
        assertNull(AssistantScreens.afterFailure(AssistantScreen.DEFAULT_APPS))
        for (screen in AssistantScreen.entries) {
            val expected = when (screen) {
                AssistantScreen.MANAGE_DEFAULT_APP -> AssistantScreen.VOICE_INPUT
                AssistantScreen.VOICE_INPUT -> AssistantScreen.DEFAULT_APPS
                AssistantScreen.DEFAULT_APPS -> null
            }
            assertEquals(expected, AssistantScreens.afterFailure(screen))
        }
    }

    @Test
    fun `every battery screen maps to its documented fallback`() {
        assertEquals(BatteryScreen.OPTIMIZATION_LIST, BatteryScreens.afterFailure(BatteryScreen.REQUEST_EXEMPTION))
        assertNull(BatteryScreens.afterFailure(BatteryScreen.OPTIMIZATION_LIST))
        for (screen in BatteryScreen.entries) {
            val expected = if (screen == BatteryScreen.REQUEST_EXEMPTION) BatteryScreen.OPTIMIZATION_LIST else null
            assertEquals(expected, BatteryScreens.afterFailure(screen))
        }
    }

    @Test
    fun `the secure assistant setting is read only when the role is missing`() {
        assertFalse(AssistantRole.needsSecureFallback(roleAvailable = true))
        assertTrue(AssistantRole.needsSecureFallback(roleAvailable = false))
    }

    @Test
    fun `the default-app screen is used only when this app does not hold the role`() {
        assertEquals(
            AssistantScreen.MANAGE_DEFAULT_APP,
            AssistantScreens.first(roleHeld = false),
        )
        assertNull(AssistantScreens.first(roleHeld = true))
        assertEquals(
            "android.intent.action.MANAGE_DEFAULT_APP",
            AssistantScreens.ACTION_MANAGE_DEFAULT_APP,
        )
        assertEquals(
            "android.intent.extra.ROLE_NAME",
            AssistantScreens.EXTRA_ROLE_NAME,
        )
    }

    @Test
    fun `a missing default-app screen falls through to voice settings then default apps`() {
        val start = AssistantScreens.first(roleHeld = false)
        assertEquals(AssistantScreen.MANAGE_DEFAULT_APP, start)
        val opened = mutableListOf<AssistantScreen>()
        val found = AssistantScreens.open(start!!) { screen ->
            opened.add(screen)
            false
        }
        assertFalse(found)
        assertEquals(
            listOf(
                AssistantScreen.MANAGE_DEFAULT_APP,
                AssistantScreen.VOICE_INPUT,
                AssistantScreen.DEFAULT_APPS,
            ),
            opened,
        )

        val voice = mutableListOf<AssistantScreen>()
        val stopped = AssistantScreens.open(AssistantScreen.MANAGE_DEFAULT_APP) { screen ->
            voice.add(screen)
            screen == AssistantScreen.VOICE_INPUT
        }
        assertTrue(stopped)
        assertEquals(
            listOf(AssistantScreen.MANAGE_DEFAULT_APP, AssistantScreen.VOICE_INPUT),
            voice,
        )
    }

    @Test
    fun `the activity does not request the assistant role and refreshes it on resume`() {
        val source = listOf("MainActivity.kt", "AssistantSection.kt").joinToString("\n") { name ->
            locateAppSource("src/main/java/app/tsukumo/live/$name").readText()
        }
        // Scanned as a whole tree so a section split into a new file stays covered.
        val all = locateAppSource("src/main/java/app/tsukumo/live/MainActivity.kt")
            .absoluteFile.parentFile!!.walkTopDown()
            .filter { it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        assertFalse(all.contains("createRequestRoleIntent"))
        assertFalse(all.contains("startActivityForResult"))
        assertTrue(source.contains("AssistantScreens.ACTION_MANAGE_DEFAULT_APP"))
        assertTrue(source.contains("RoleManager.ROLE_ASSISTANT"))
        assertTrue(source.contains("ActivityNotFoundException"))
        assertTrue(source.contains("SecurityException"))
        val resume = source.substringAfter("fun onResume()").substringBefore("fun onPause()")
        assertTrue(resume.contains("refresh()"))
    }

    @Test
    fun `battery settings stay on the list when the request screen is missing`() {
        assertEquals(BatteryScreen.OPTIMIZATION_LIST, BatteryScreens.first(alreadyExempt = true))
        assertEquals(BatteryScreen.REQUEST_EXEMPTION, BatteryScreens.first(alreadyExempt = false))

        val opened = mutableListOf<BatteryScreen>()
        BatteryScreens.open(BatteryScreens.first(alreadyExempt = false)) { screen ->
            opened.add(screen)
            false
        }
        assertEquals(
            listOf(BatteryScreen.REQUEST_EXEMPTION, BatteryScreen.OPTIMIZATION_LIST),
            opened,
        )

        val exempt = mutableListOf<BatteryScreen>()
        BatteryScreens.open(BatteryScreens.first(alreadyExempt = true)) { screen ->
            exempt.add(screen)
            false
        }
        assertEquals(listOf(BatteryScreen.OPTIMIZATION_LIST), exempt)

        val firstTry = mutableListOf<BatteryScreen>()
        BatteryScreens.open(BatteryScreen.REQUEST_EXEMPTION) { screen ->
            firstTry.add(screen)
            true
        }
        assertEquals(listOf(BatteryScreen.REQUEST_EXEMPTION), firstTry)
    }

    @Test
    fun `a rejected wake-word start from the assistant shows the dismissible notice`() {
        assertEquals(StartAttempt.QUIET, BootListen.afterStartAttempt(ListenStart.STARTED))
        assertEquals(
            StartAttempt.SHOW_STOPPED_NOTICE,
            BootListen.afterStartAttempt(ListenStart.DENIED),
        )
        // A missing permission already posts the notice that opens the app;
        // the assistant must not overwrite it with the resume one.
        assertEquals(StartAttempt.QUIET, BootListen.afterStartAttempt(ListenStart.MIC_MISSING))
        assertFalse(WakeTray.STOPPED_ONGOING)
        assertTrue(WakeTray.STOPPED_AUTO_CANCEL)
        assertTrue(WakeTray.STOPPED_ID != WakeTray.LISTENING_ID)
        assertEquals("wake_word", WakeTray.CHANNEL_ID)
        assertEquals(43, WakeTray.STOPPED_ID)
    }

    private fun locateAppSource(relative: String): File {
        val candidates = listOf(
            File(relative),
            File("app/$relative"),
            File("../app/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("$relative not found from ${File(".").absolutePath}")
    }
}

class AssistantManifestTest {
    @Test
    fun `the manifest publishes a bindable voice interaction service`() {
        val manifest = document("src/main/AndroidManifest.xml")
        val services = manifest.getElementsByTagName("service")
        val interaction = service(services, ".AssistantVoiceInteractionService")
        assertEquals(
            "android.permission.BIND_VOICE_INTERACTION",
            attr(interaction, "permission"),
        )
        assertEquals("true", attr(interaction, "exported"))
        val actions = interaction.childActions()
        assertTrue(actions.contains("android.service.voice.VoiceInteractionService"))
        val resource = interaction.childMeta("android.voice_interaction")
        assertEquals("@xml/voice_interaction_service", resource)

        val session = service(services, ".AssistantVoiceSessionService")
        assertEquals("android.permission.BIND_VOICE_INTERACTION", attr(session, "permission"))
        assertEquals("true", attr(session, "exported"))

        val recognition = service(services, ".AssistantRecognitionService")
        assertEquals(
            "android.permission.BIND_RECOGNITION_SERVICE",
            attr(recognition, "permission"),
        )
        assertEquals("true", attr(recognition, "exported"))
        assertEquals("@xml/recognition_service", recognition.childMeta("android.speech"))
        assertTrue(recognition.childActions().contains("android.speech.RecognitionService"))
    }

    @Test
    fun `the recognition metadata points at the in-app settings`() {
        val root = document("src/main/res/xml/recognition_service.xml").documentElement
        assertEquals("recognition-service", root.nodeName)
        assertEquals(
            "app.tsukumo.live.MainActivity",
            attr(root, "settingsActivity"),
        )
    }

    @Test
    fun `the metadata names the session and allows the keyguard`() {
        val root = document("src/main/res/xml/voice_interaction_service.xml").documentElement
        assertEquals("voice-interaction-service", root.nodeName)
        assertEquals(
            "app.tsukumo.live.AssistantVoiceSessionService",
            attr(root, "sessionService"),
        )
        assertEquals(
            "app.tsukumo.live.AssistantRecognitionService",
            attr(root, "recognitionService"),
        )
        assertEquals(
            "app.tsukumo.live.MainActivity",
            attr(root, "settingsActivity"),
        )
        assertEquals("true", attr(root, "supportsAssist"))
        assertEquals("true", attr(root, "supportsLaunchVoiceAssistFromKeyguard"))
    }

    private fun document(relative: String): org.w3c.dom.Document {
        val file = locate(relative)
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        return factory.newDocumentBuilder().parse(file)
    }

    private fun locate(relative: String): File {
        val candidates = listOf(
            File(relative),
            File("app/$relative"),
            File("../app/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("$relative not found from ${File(".").absolutePath}")
    }

    private fun service(services: org.w3c.dom.NodeList, name: String): Node {
        for (index in 0 until services.length) {
            val node = services.item(index)
            if (attr(node, "name") == name) return node
        }
        error("service $name not in the manifest")
    }

    private fun attr(node: Node, localName: String): String {
        val attributes = node.attributes ?: error("no attributes on ${node.nodeName}")
        val plain = attributes.getNamedItem(localName)?.nodeValue
        if (plain != null) return plain
        val prefixed = attributes.getNamedItem("android:$localName")?.nodeValue
        if (prefixed != null) return prefixed
        val namespaced = attributes.getNamedItemNS(
            "http://schemas.android.com/apk/res/android",
            localName,
        )?.nodeValue
        return namespaced ?: error("missing $localName on ${node.nodeName}")
    }

    private fun Node.childActions(): List<String> {
        val names = mutableListOf<String>()
        val children = childNodes ?: return names
        for (index in 0 until children.length) {
            val child = children.item(index)
            if (child.nodeName == "action") names.add(attr(child, "name"))
            names.addAll(child.childActions())
        }
        return names
    }

    private fun Node.childMeta(metaName: String): String {
        val children = childNodes ?: error("no children")
        for (index in 0 until children.length) {
            val child = children.item(index)
            if (child.nodeName == "meta-data" && attr(child, "name") == metaName) {
                return attr(child, "resource")
            }
            if (child.hasChildNodes()) {
                val nested = runCatching { child.childMeta(metaName) }.getOrNull()
                if (nested != null) return nested
            }
        }
        error("meta-data $metaName not found")
    }
}
