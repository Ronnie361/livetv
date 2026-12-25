package `is`.live.tv.data.jio

object JioClock {
    @Volatile
    private var offsetMs: Long = 0L

    fun nowMs(): Long = System.currentTimeMillis() + offsetMs

    fun learn(serverDateMs: Long) {
        if (serverDateMs > 0L) {
            offsetMs = serverDateMs - System.currentTimeMillis()
        }
    }
}

data class JioAuthData(
    val ssoToken: String,
    val authToken: String,
    val crmid: String,
    val uniqueId: String,
    val deviceId: String,
    val userId: String,
    val refreshToken: String = ""
)

data class JioChannel(
    val id: String,
    val name: String,
    val logoUrl: String,
    val group: String,
    val channelNumber: Int,
    val language: String,
    val isDrm: Boolean = false,
    val isCatchup: Boolean = false,
    val stbNumber: Int = 0,
    val isPremium: Boolean = false,
    val planType: String = "",
    val businessType: String = "",
    val streamUrl: String = "",
    val licenseUrl: String = "",
    val isThirdParty: Boolean = false
)

data class ZeeChannel(
    val id: String,
    val name: String,
    val logoUrl: String,
    val group: String,
    val channelNumber: Int,
    val streamUrl: String,
    val cookie: String = "",
    val userAgent: String = "@shoebbro",
    val referer: String = "https://www.jiotv.com/",
    val origin: String = "https://www.jiotv.com",
    val licenseKey: String = "",
    val isMpd: Boolean = true,
    val language: String = "Hindi",
    val stbNumber: Int = 0
)

data class CatchupParams(
    val srno: String,
    val programId: String = "",
    val beginMs: Long,
    val endMs: Long,
    val showtime: String = ""
)

data class EpgProgram(
    val title: String,
    val description: String = "",
    val startMs: Long,
    val stopMs: Long,
    val srno: String? = null,
    val showId: String? = null,
    val showtime: String? = null,
    val catchup: Boolean = false
)

data class CatchupRequest(
    val channelId: String,
    val title: String,
    val srno: String,
    val showId: String,
    val startMs: Long,
    val stopMs: Long,
    val showtime: String
) {
    fun toParams(): CatchupParams = CatchupParams(
        srno = srno,
        programId = showId,
        beginMs = startMs,
        endMs = stopMs,
        showtime = showtime
    )
}

data class JioStreamData(
    val streamUrl: String,
    val licenseUrl: String,
    val isMpd: Boolean,
    val headers: Map<String, String>,
    val licenseHeaders: Map<String, String>,
    val via: String = "",
    val isCatchup: Boolean = false
)

class JioSessionExpiredException(message: String) : Exception(message)
open class JioChannelBlockedException(message: String) : Exception(message)
class JioChannelNotInPlanException(message: String = "This channel isn't in your Jio plan.") :
    JioChannelBlockedException(message)
class JioAllChannelsRefusedException(message: String) : Exception(message)
class JioChannelUnavailableException(message: String) : Exception(message)
