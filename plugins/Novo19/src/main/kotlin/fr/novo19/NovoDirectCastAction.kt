package fr.novo19

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastContext
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The TV fetches video segments from the CDN; the phone relays the manifest and licenses. */
class NovoDirectCastAction : NovoCastAction(relayMedia = false, "NOVO19 direct Chromecast (relay)")

/**
 * The TV fetches video segments from the phone too, for a TV the CDN refuses although the phone
 * plays: a CDN can bind its links to the address that resolved them, which a TV on another
 * network (a hotel's) does not share.
 */
class NovoPhoneRelayCastAction : NovoCastAction(relayMedia = true, "NOVO19 Chromecast (video via phone)")

/**
 * Sends LOAD explicitly, independently of the host's cached links and Cast launch helper.
 * CloudStream identifies an action by its class, so each variant is a subclass.
 */
abstract class NovoCastAction(private val relayMedia: Boolean, label: String) : VideoClickAction() {
    override val name = txt(label)
    override fun shouldShow(context: Context?, video: ResultEpisode?): Boolean = context != null && video?.apiName == "NOVO19"

    override suspend fun runAction(context: Context?, video: ResultEpisode, result: LinkLoadingResult, index: Int?) {
        val activity = context ?: throw ErrorLoadingException("Open the replay details to start Chromecast.")
        val session = withContext(Dispatchers.Main) {
            NovoRuntime.cast.observe()
            CastContext.getSharedInstance(activity).sessionManager.currentCastSession?.takeIf {
                it.applicationMetadata?.applicationId == CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
            } ?: throw ErrorLoadingException("Connect CloudStream to the TV using its Chromecast button first.")
        }
        try {
            val stream = withContext(Dispatchers.IO) { NovoRuntime.client.playback(video.data) }
            check(!relayMedia || stream.license != null) {
                "video via phone applies to protected replays only. Use NOVO19 direct Chromecast (relay)."
            }
            // Unprotected DASH needs no headers, so the TV can fetch it directly.
            val url = if (stream.license == null) stream.url else NovoRuntime.cast.link(stream, relayMedia)
            withContext(Dispatchers.Main) {
                check(CastContext.getSharedInstance(activity).sessionManager.currentCastSession === session) {
                    "The Chromecast session has changed."
                }
                val client = checkNotNull(session.remoteMediaClient)
                client.load(NovoDirectCastRequest.build(url, video.name ?: "NOVO19 replay", video.position)).setResultCallback { response ->
                    if (!response.status.isSuccess) NovoRuntime.castMessage("The TV rejected NOVO19 playback (code ${response.status.statusCode}).")
                }
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            throw ErrorLoadingException("The NOVO19 Chromecast relay failed: ${error.message ?: "unknown error"}")
        }
    }
}
