package com.notflix.tv.data

import kotlinx.serialization.Serializable

/*
 * Wire models and pure helpers for the server's playback-quality presets, source limits and device
 * sign-in (server: src/lib/source-quality.ts, src/app/api/playback/sources, src/lib/device-auth.ts).
 * Every field is optional: an older server simply omits them, and the app then behaves as before
 * (every release listed, no presets, password sign-in only).
 */

/** GET /api/health beyond what ServerVerifier needs: which sign-in methods and features exist. */
@Serializable
data class HealthInfo(
    val auth: List<String> = listOf("password"),
    val features: List<String> = emptyList(),
) {
    val deviceSignIn: Boolean get() = "device" in auth
    /** False on servers where authentik is the only sign-in: the app then offers no password form. */
    val passwordSignIn: Boolean get() = "password" in auth
}

/** POST /api/auth/device/start */
@Serializable
data class DeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String? = null,
    val expiresIn: Int = 600,
    val interval: Int = 5,
)

sealed interface DevicePoll {
    data object Pending : DevicePoll
    data object SlowDown : DevicePoll
    data object Approved : DevicePoll
    data object Denied : DevicePoll
    data object Expired : DevicePoll
    data class Failed(val message: String) : DevicePoll
}

sealed interface CreateProfileResult {
    data class Created(val profile: Profile?, val state: UserState?) : CreateProfileResult
    /** Older rule for password sign-ins: adding an unrestricted profile next to a Kids profile needs the account password. */
    data class PasswordRequired(val message: String) : CreateProfileResult
    data class Refused(val message: String) : CreateProfileResult
}

/** The four presets offered when a profile is created (server: PROFILE_QUALITY_PRESETS). */
enum class QualityPreset(val id: String, val label: String, val help: String) {
    P720("720p", "720p", "Up to 720p, under 1.9 GB per video. Smallest files."),
    P1080("1080p", "1080p", "Up to 1080p, under 4.9 GB per video."),
    P4K("4k", "4K", "Up to 4K, under 7 GB per video."),
    P4K_UNLIMITED("4k-unlimited", "4K · No size limit", "Up to 4K, any file size. Needs a fast connection.");

    companion object {
        /** What a new profile gets unless the creator picks another preset. */
        val DEFAULT = P720
    }
}

/** sourceQuality in /api/playback/sources and /api/playback/start answers. */
@Serializable
data class SourceQualityView(
    val preset: String = "",
    val label: String = "",
    /** "Auto picks up to 720p." */
    val summary: String? = null,
    val maxResolution: Int? = null,
    val active: Boolean = false,
    /** Start answers: how the release that is playing relates to the limit. */
    val status: String? = null,
    val reasons: List<String> = emptyList(),
)

@Serializable
data class LimitVerdict(val status: String = "within", val reasons: List<String> = emptyList())

@Serializable
data class SourceFacts(
    val resolution: Int? = null,
    val resolutionFrom: String? = null,
    val fileBytes: Long? = null,
    val fileBytesFrom: String? = null,
    val pack: Boolean = false,
    val packBytes: Long? = null,
)

@Serializable
data class SourceTraits(
    val resolution: Int? = null,
    val videoCodec: String? = null,
    val hdr: Boolean = false,
    val dolbyVision: Boolean = false,
    val sourceType: String? = null,
)

@Serializable
data class PlaybackPrediction(val mode: String = "", val modeLabel: String = "")

/** Pure rules for the Source list (unit tested). */
object SourceChoices {
    private val GB = 1_000_000_000L

    fun status(c: SourceCandidate): String = c.limit?.status ?: "within"

    fun withinLimit(c: SourceCandidate): Boolean = status(c) == "within"

    /** By default only releases within the profile's limit (plus the one playing); everything with [showAll]. */
    fun visible(candidates: List<SourceCandidate>, showAll: Boolean, currentIndex: Int?): List<SourceCandidate> =
        if (showAll) candidates else candidates.filter { withinLimit(it) || it.index == currentIndex }

    fun hiddenCount(candidates: List<SourceCandidate>, currentIndex: Int?): Int =
        candidates.count { !withinLimit(it) && it.index != currentIndex }

    fun noneWithin(candidates: List<SourceCandidate>): Boolean = candidates.isNotEmpty() && candidates.none(::withinLimit)

    fun resolutionLabel(res: Int?): String? = when {
        res == null -> null
        res >= 2160 -> "4K"
        else -> "${res}p"
    }

    /** Decimal GB, truncated (never rounded up into a limit), like the website. */
    fun sizeLabel(bytes: Long?): String? = when {
        bytes == null -> null
        bytes >= GB -> {
            val hundredths = bytes / 10_000_000L
            val whole = hundredths / 100
            val frac = hundredths % 100
            when {
                frac == 0L -> "$whole GB"
                frac % 10 == 0L -> "$whole.${frac / 10} GB"
                else -> "$whole.${frac.toString().padStart(2, '0')} GB"
            }
        }
        else -> "${bytes / 1_000_000L} MB"
    }

    val SOURCE_TYPES = mapOf(
        "cam" to "CAM", "ts" to "Telesync", "tc" to "Telecine", "scr" to "Screener", "hdtv" to "HDTV",
        "dvdrip" to "DVDRip", "web" to "WEB", "web-dl" to "WEB-DL", "webrip" to "WEBRip", "bdrip" to "BDRip", "remux" to "REMUX",
    )

    /** Short explanations shown under "About these labels". */
    val SOURCE_TYPE_HELP = listOf(
        "CAM" to "Filmed in a cinema. Lowest quality.",
        "Telesync" to "Cinema camera video with separately recorded sound.",
        "WEB-DL" to "From a streaming service, usually not re-encoded.",
        "WEBRip" to "Captured or re-encoded from a stream. Quality varies.",
        "BDRip" to "Blu-ray Disc Rip: encoded from a Blu-ray. Smaller than a REMUX.",
        "REMUX" to "The disc's original streams in a new container, not re-encoded. Large files.",
    )

    val MODES = mapOf(
        "DirectPlay" to "Direct Play",
        "Remux" to "Repackage",
        "AudioTranscode" to "Audio Conversion",
        "VideoTranscode" to "Video Transcode",
    )

    fun modeLabel(mode: String?): String? = mode?.let { MODES[it] }

    /** "720p · 1.19 GB · BDRip · H.264 · Direct Play" */
    fun facts(c: SourceCandidate, playingMode: String? = null): String {
        val f = c.facts
        val v = c.verified?.video
        val res = resolutionLabel(f?.resolution ?: v?.height?.let { h -> if (h >= 1800) 2160 else if (h >= 900) 1080 else if (h >= 650) 720 else 480 } ?: c.traits?.resolution)
        val size = when {
            f?.fileBytes != null -> sizeLabel(f.fileBytes) + if (f.pack) " episode" else ""
            f?.packBytes != null -> "${sizeLabel(f.packBytes)} pack"
            else -> null
        }
        val type = c.traits?.sourceType?.let { SOURCE_TYPES[it] }
        val codec = (v?.codec ?: c.traits?.videoCodec)?.takeIf { it != "other" }?.let { if (it.equals("h264", true)) "H.264" else it.uppercase() }
        val hdr = when {
            v?.dynamicRange != null && v.dynamicRange != "SDR" -> v.dynamicRange
            c.traits?.dolbyVision == true -> "Dolby Vision"
            c.traits?.hdr == true -> "HDR"
            else -> null
        }
        val mode = modeLabel(playingMode ?: c.prediction?.mode)
        return listOfNotNull(res, size, type, codec, hdr, mode).joinToString(" · ")
    }

    /** Why a release is outside the limit or unknown ("4K is above 720p · 12.35 GB is not under 1.9 GB"). */
    fun reason(c: SourceCandidate): String? = c.limit?.takeIf { it.status != "within" }?.reasons?.joinToString(" · ")?.ifBlank { null }
}
