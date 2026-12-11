package com.iag.lightstick

import java.net.URI

internal const val MAX_CLOUD_VIDEO_URL_CHARS = 2048

internal fun requireCloudVideoUrl(value: String): String {
    require(Character.codePointCount(value, 0, value.length) in 1..MAX_CLOUD_VIDEO_URL_CHARS &&
        value.none { it.isISOControl() || it.isWhitespace() }) { "云端视频链接格式错误" }
    val uri = URI(value)
    val authority = uri.rawAuthority.orEmpty()
    // Check the raw authority even when URI treats it as a registry-based name.
    require(uri.scheme.equals("https", ignoreCase = true) && authority.isNotEmpty() &&
        !authority.startsWith(':') && authority.none { it == '@' || it == '%' }) { "云端视频链接格式错误" }
    return value
}

internal fun launchArrangementVideo(url: String?, launch: (String) -> Unit): Boolean {
    if (url.isNullOrBlank()) return false
    launch(url)
    return true
}
