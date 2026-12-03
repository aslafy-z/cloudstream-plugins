package fr.novo19

import org.junit.Assert.*
import org.junit.Test

internal val novoManifest = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013" mediaPresentationDuration="PT44M27.28S">
  <Period><AdaptationSet><ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"><cenc:pssh>AAECAw==</cenc:pssh></ContentProtection>
  <Representation id="video"><SegmentTemplate media="track-${'$'}Number${'$'}.m4s" initialization="init.mp4"/></Representation></AdaptationSet></Period>
</MPD>"""

class NovoCastManifestTest {
    @Test fun `manifest advertises license relay and preserves encrypted media references`() {
        val result = NovoCastManifest.rewrite(novoManifest, "https://cdn.test/video/dash.mpd?token=cdn", "http://192.0.2.1/session/license").manifest.toString(Charsets.UTF_8)
        assertTrue(result.contains("<BaseURL>https://cdn.test/video/</BaseURL>"))
        assertTrue(result.contains("http://192.0.2.1/session/license"))
        assertTrue(result.contains("AAECAw=="))
        assertTrue(result.contains("track-${'$'}Number${'$'}.m4s"))
        assertTrue(result.contains("PT44M27.28S"))
        assertFalse(result.contains("?token=cdn"))
    }

    @Test fun `existing relative BaseURL resolves against the final manifest URL`() {
        val xml = novoManifest.replace("<Period>", "<BaseURL>../media/</BaseURL><Period>")
        val result = NovoCastManifest.rewrite(xml, "https://cdn.test/video/dash.mpd", "http://192.0.2.1/license").manifest.toString(Charsets.UTF_8)
        assertTrue(result.contains("<BaseURL>https://cdn.test/media/</BaseURL>"))
    }

    @Test fun `relayed media points every segment at the phone and keeps the CDN directory for the relay`() {
        val xml = novoManifest.replace("init.mp4", "https://cdn.test/token/video/init.mp4")
            .replace("track-${'$'}Number${'$'}.m4s", "track-${'$'}Number%05d${'$'}.m4s")
        val rewritten = NovoCastManifest.rewrite(xml, "https://cdn.test/token/video/dash.mpd",
            "http://192.0.2.1/s/license", "http://192.0.2.1/s/media/")
        val result = rewritten.manifest.toString(Charsets.UTF_8)
        assertEquals("https://cdn.test/token/video/", rewritten.mediaBase.toString())
        assertTrue(result.contains("<BaseURL>http://192.0.2.1/s/media/</BaseURL>"))
        assertTrue(result.contains("initialization=\"http://192.0.2.1/s/media/init.mp4\""))
        assertTrue(result.contains("track-${'$'}Number%05d${'$'}.m4s"))
        assertTrue(result.contains("http://192.0.2.1/s/license"))
        assertFalse(result.contains("cdn.test"))
    }

    @Test fun `relayed media refuses references the TV could fetch around the relay`() {
        for (reference in listOf("https://other.test/init.mp4", "//other.test/init.mp4", "https://cdn.test/video/../x/init.mp4")) {
            val xml = novoManifest.replace("init.mp4", reference)
            assertThrows(IllegalArgumentException::class.java) {
                NovoCastManifest.rewrite(xml, "https://cdn.test/video/dash.mpd", "http://192.0.2.1/s/license", "http://192.0.2.1/s/media/")
            }
        }
    }

    @Test fun `external entity declarations are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            NovoCastManifest.rewrite("<!DOCTYPE MPD [<!ENTITY secret SYSTEM 'file:///etc/passwd'>]>$novoManifest", "https://cdn.test/dash.mpd", "http://192.0.2.1/license")
        }
    }

    @Test fun `manifest without Widevine is rejected explicitly`() {
        assertThrows(IllegalArgumentException::class.java) {
            NovoCastManifest.rewrite("""<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"/>""", "https://cdn.test/dash.mpd", "http://192.0.2.1/license")
        }
    }
}
