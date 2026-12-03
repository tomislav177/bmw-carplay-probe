package io.bimmergestalt.bmwcarplay.net

/**
 * Pure-Kotlin health, dead-network detection, and reconnect policies for BMW CarPlay Wi-Fi.
 *
 * Addresses a real-world Samsung One UI / Android 17 edge case captured in live highway logs
 * (`session_20261203_163026.log`, 17:20:48–17:21:51): when BMW tears down its hotspot (`net=133`),
 * Android may omit `NetworkCallback.onLost()`, leaving a zombie `Network` handle whose sockets fail
 * immediately with `Binding socket to network 133 failed: ENONET (Machine is not on the network)`.
 */
object CarWifiHealthPolicy {

    enum class WifiCredentialsAction {
        /** Same Wi-Fi config is genuinely alive and CarPlay is already running — no action needed. */
        KEEP_ACTIVE_SESSION,

        /** Same Wi-Fi config is genuinely alive right now — skip Wi-Fi join and probe AirPlay `/info`. */
        REUSE_LIVE_WIFI_FOR_AIRPLAY,

        /** Same Wi-Fi config already has an in-flight `WifiNetworkSpecifier` request — keep waiting. */
        WAIT_FOR_IN_FLIGHT_SPECIFIER,

        /** Previous `carNetwork` is dead/missing or credentials changed — connect Wi-Fi fresh. */
        CONNECT_WIFI_FRESH,
    }

    enum class WifiJoinLaunchMode {
        /** Activity is in foreground or user triggered a manual test — launch specifier directly. */
        FOREGROUND_IMMEDIATE,

        /**
         * Activity is in background (e.g. Google Maps mirrored during a highway drive), but this
         * exact BMW Wi-Fi config already connected earlier in this session — attempt silent
         * auto-reconnect via `WifiNetworkSpecifier` (backed by our active Foreground Service) and
         * arm a delayed heads-up notification fallback in case One UI requires foreground focus.
         */
        BACKGROUND_AUTO_RECONNECT_WITH_FALLBACK,

        /**
         * Activity is in background and this Wi-Fi config has never connected yet in this session —
         * defer to foreground and immediately notify the user so the first-time Samsung dialog is
         * not silently blocked by BAL.
         */
        DEFER_TO_FOREGROUND_ALERT,
    }

    private const val MAX_CAUSE_DEPTH = 6

    /**
     * Returns `true` when [t] (or its cause chain) definitively proves that the Android [android.net.Network]
     * handle (`netId`) or underlying Wi-Fi interface is dead in `netd` (`ENONET`, `ENETDOWN`,
     * `ENODEV`, or `Binding socket to network ... failed`).
     *
     * Intentionally excludes transient peer errors (`ECONNREFUSED`, `ETIMEDOUT`, `EHOSTUNREACH`,
     * `EOF`, `Broken pipe`) that happen normally while BMW's AirPlay daemon is still booting.
     */
    fun isDefiniteDeadNetworkError(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < MAX_CAUSE_DEPTH) {
            if (isDefiniteDeadNetworkErrorMessage(cur.message)) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    fun isDefiniteDeadNetworkErrorMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return message.contains("ENONET", ignoreCase = true) ||
            message.contains("Machine is not on the network", ignoreCase = true) ||
            message.contains("Binding socket to network", ignoreCase = true) ||
            message.contains("ENETDOWN", ignoreCase = true) ||
            message.contains("Network is down", ignoreCase = true) ||
            message.contains("ENODEV", ignoreCase = true) ||
            message.contains("No such device", ignoreCase = true)
    }

    /**
     * Returns `true` when [t] indicates `ENETUNREACH` / `Network is unreachable`.
     */
    fun isNetworkUnreachableError(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < MAX_CAUSE_DEPTH) {
            if (isNetworkUnreachableMessage(cur.message)) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    fun isNetworkUnreachableMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return message.contains("ENETUNREACH", ignoreCase = true) ||
            message.contains("Network is unreachable", ignoreCase = true)
    }

    /**
     * Evaluates an exception thrown by `carNetwork.socketFactory.createSocket()` (which binds the
     * unbound socket fd to `netId` before any remote host is contacted).
     */
    fun isDeadNetworkSocketCreateError(t: Throwable): Boolean =
        isDefiniteDeadNetworkError(t) || isNetworkUnreachableError(t)

    /**
     * Evaluates an exception thrown by `socket.connect(...)` / I/O on `carNetwork`.
     * Ignores `ENETUNREACH` on IPv6 link-local targets so an unconfigured IPv6 route never
     * tears down a healthy IPv4 BMW CarPlay Wi-Fi connection.
     */
    fun isDeadNetworkConnectError(t: Throwable, isIpv6Target: Boolean): Boolean {
        if (isDefiniteDeadNetworkError(t)) return true
        if (isIpv6Target) return false
        return isNetworkUnreachableError(t)
    }

    /**
     * Returns `true` when a CarPlay RTSP/video teardown reason suggests the local Wi-Fi link may
     * have collapsed silently (`Software caused connection abort` / `ECONNABORTED` / `ENONET`),
     * warranting immediate liveness verification.
     */
    fun isLikelyWifiCollapseReason(reasonHr: String?): Boolean {
        if (reasonHr.isNullOrBlank()) return false
        return isDefiniteDeadNetworkErrorMessage(reasonHr) ||
            isNetworkUnreachableMessage(reasonHr) ||
            reasonHr.contains("Software caused connection abort", ignoreCase = true) ||
            reasonHr.contains("ECONNABORTED", ignoreCase = true)
    }

    /**
     * Decides how `ProbeOrchestrator` should react when BMW sends `0x5703` Wi-Fi credentials.
     *
     * Crucial invariant: a cached `CarNetworkInfo` whose underlying Android `Network` is no longer
     * alive (`activeCarNetworkAlive == false`) MUST always fall through to [WifiCredentialsAction.CONNECT_WIFI_FRESH],
     * even if `sameConfigAsPrevious` and `specifierRequestActive` are both `true`.
     */
    fun decideActionOnWifiCredentials(
        sameConfigAsPrevious: Boolean,
        hasActiveCarNetwork: Boolean,
        activeCarNetworkAlive: Boolean,
        specifierRequestActive: Boolean,
        airPlayInfoSucceeded: Boolean,
    ): WifiCredentialsAction {
        if (!sameConfigAsPrevious) {
            return WifiCredentialsAction.CONNECT_WIFI_FRESH
        }
        if (hasActiveCarNetwork) {
            if (!activeCarNetworkAlive) {
                return WifiCredentialsAction.CONNECT_WIFI_FRESH
            }
            return if (airPlayInfoSucceeded) {
                WifiCredentialsAction.KEEP_ACTIVE_SESSION
            } else {
                WifiCredentialsAction.REUSE_LIVE_WIFI_FOR_AIRPLAY
            }
        }
        return if (specifierRequestActive) {
            WifiCredentialsAction.WAIT_FOR_IN_FLIGHT_SPECIFIER
        } else {
            WifiCredentialsAction.CONNECT_WIFI_FRESH
        }
    }

    /**
     * Decides whether to invoke `WifiNetworkSpecifier` immediately in foreground, attempt a
     * hands-free background auto-reconnect with delayed notification fallback, or defer to
     * foreground with an immediate notification.
     */
    fun decideWifiJoinLaunchMode(
        forceImmediate: Boolean,
        activityInForeground: Boolean,
        previouslyConnectedSameConfig: Boolean,
    ): WifiJoinLaunchMode = when {
        forceImmediate || activityInForeground -> WifiJoinLaunchMode.FOREGROUND_IMMEDIATE
        previouslyConnectedSameConfig -> WifiJoinLaunchMode.BACKGROUND_AUTO_RECONNECT_WITH_FALLBACK
        else -> WifiJoinLaunchMode.DEFER_TO_FOREGROUND_ALERT
    }
}
