package fr.francetv

import org.junit.Assert.*
import org.junit.Test

internal val castManifest = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013" mediaPresentationDuration="PT52M3.12S">
  <Period><AdaptationSet><ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>
  <ContentProtection schemeIdUri="urn:uuid:EDEF8BA9-79D6-4ACE-A3C8-27DCD51D21ED"><cenc:pssh>AAECAw==</cenc:pssh></ContentProtection>
  <Representation id="video"><SegmentTemplate media="replay-${'$'}Time${'$'}.dash" initialization="replay-init.dash"/></Representation></AdaptationSet></Period>
</MPD>"""

class FranceTVCastManifestTest {
    @Test fun `manifest advertises license relay and keeps the tokenized CDN path`() {
        val result = FranceTVCastManifest.rewrite(castManifest, "https://cdn.test/token-path/ftv/replay.ism/manifest.mpd?",
            "http://192.0.2.1/session/license").manifest.toString(Charsets.UTF_8)
        assertTrue(result.contains("<BaseURL>https://cdn.test/token-path/ftv/replay.ism/</BaseURL>"))
        assertTrue(result.contains("dashif:Laurl"))
        assertTrue(result.contains("licenseUrl=\"http://192.0.2.1/session/license\""))
        assertTrue(result.contains("AAECAw=="))
        assertTrue(result.contains("replay-${'$'}Time${'$'}.dash"))
        assertTrue(result.contains("PT52M3.12S"))
    }

    @Test fun `existing relative BaseURL resolves against the final manifest URL`() {
        val xml = castManifest.replace("<Period>", "<BaseURL>../media/</BaseURL><Period>")
        val result = FranceTVCastManifest.rewrite(xml, "https://cdn.test/video/dash.mpd", "http://192.0.2.1/license").manifest.toString(Charsets.UTF_8)
        assertTrue(result.contains("<BaseURL>https://cdn.test/media/</BaseURL>"))
    }

    @Test fun `relayed media points every segment at the phone and keeps the CDN directory for the relay`() {
        val xml = castManifest.replace("replay-init.dash", "https://cdn.test/token/video/replay-init.dash")
            .replace("replay-${'$'}Time${'$'}.dash", "replay-${'$'}Time%05d${'$'}.dash")
        val rewritten = FranceTVCastManifest.rewrite(xml, "https://cdn.test/token/video/dash.mpd",
            "http://192.0.2.1/s/license", "http://192.0.2.1/s/media/")
        val result = rewritten.manifest.toString(Charsets.UTF_8)
        assertEquals("https://cdn.test/token/video/", rewritten.mediaBase.toString())
        assertTrue(result.contains("<BaseURL>http://192.0.2.1/s/media/</BaseURL>"))
        assertTrue(result.contains("initialization=\"http://192.0.2.1/s/media/replay-init.dash\""))
        assertTrue(result.contains("replay-${'$'}Time%05d${'$'}.dash"))
        assertTrue(result.contains("http://192.0.2.1/s/license"))
        assertFalse(result.contains("cdn.test"))
    }

    @Test fun `relayed media refuses references the TV could fetch around the relay`() {
        for (reference in listOf("https://other.test/replay-init.dash", "//other.test/replay-init.dash", "https://cdn.test/video/../x/replay-init.dash")) {
            val xml = castManifest.replace("replay-init.dash", reference)
            assertThrows(IllegalArgumentException::class.java) {
                FranceTVCastManifest.rewrite(xml, "https://cdn.test/video/dash.mpd", "http://192.0.2.1/s/license", "http://192.0.2.1/s/media/")
            }
        }
    }

    @Test fun `external entity declarations are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            FranceTVCastManifest.rewrite("<!DOCTYPE MPD [<!ENTITY secret SYSTEM 'file:///etc/passwd'>]>$castManifest", "https://cdn.test/dash.mpd", "http://192.0.2.1/license")
        }
    }

    @Test fun `manifest without Widevine is rejected explicitly`() {
        assertThrows(IllegalArgumentException::class.java) {
            FranceTVCastManifest.rewrite("""<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"/>""", "https://cdn.test/dash.mpd", "http://192.0.2.1/license")
        }
    }
}
