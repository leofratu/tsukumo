package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class StoppedNoticeManifestTest {
    @Test
    fun `the stopped notice receiver works before the first unlock`() {
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map(::File)
            .first { it.isFile }
        val receivers = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(file)
            .getElementsByTagName("receiver")
        val receiver = (0 until receivers.length)
            .map { receivers.item(it) as Element }
            .single { it.getAttribute("android:name") == ".StoppedNoticeReceiver" }
        assertEquals("true", receiver.getAttribute("android:directBootAware"))
    }
}
