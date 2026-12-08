package com.jiche.carwith.screen

import android.system.ErrnoException
import android.system.OsConstants
import java.net.BindException

/** Distinguish a busy PXC port from a stale SoftAP address before choosing the recovery. */
internal enum class PxcBindFailure {
    PORT_IN_USE,
    ADDRESS_UNAVAILABLE,
    OTHER,
    ;

    companion object {
        fun classify(error: Throwable): PxcBindFailure {
            val causes = generateSequence(error) { it.cause }.take(8).toList()
            val errno = causes.filterIsInstance<ErrnoException>().firstOrNull()?.errno
            if (errno != null) {
                return when (errno) {
                    OsConstants.EADDRINUSE -> PORT_IN_USE
                    OsConstants.EADDRNOTAVAIL -> ADDRESS_UNAVAILABLE
                    else -> OTHER
                }
            }
            // Some builds preserve only the errno name in a BindException message.
            val detail = causes.filterIsInstance<BindException>()
                .joinToString(" ") { it.message.orEmpty() }
            return when {
                ADDRESS_UNAVAILABLE_TEXT.containsMatchIn(detail) -> ADDRESS_UNAVAILABLE
                PORT_IN_USE_TEXT.containsMatchIn(detail) -> PORT_IN_USE
                else -> OTHER
            }
        }

        private val ADDRESS_UNAVAILABLE_TEXT = Regex(
            "\\bEADDRNOTAVAIL\\b|cannot assign requested address",
            RegexOption.IGNORE_CASE,
        )
        private val PORT_IN_USE_TEXT = Regex(
            "\\bEADDRINUSE\\b|address already in use",
            RegexOption.IGNORE_CASE,
        )
    }
}
