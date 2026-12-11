package com.example.auroratv

/** Pure-JVM request generations prevent a cancelled start from publishing a later connection. */
internal class VpnLifecyclePolicy {
    private var generation = 0L
    private var stopped = false

    @Synchronized fun start(): Long {
        stopped = false
        return ++generation
    }
    @Synchronized fun stop() { stopped = true; generation++ }
    @Synchronized fun isCurrent(request: Long): Boolean = !stopped && request == generation

    companion object {
        fun isPhysicalInternet(hasInternet: Boolean, isVpn: Boolean): Boolean = hasInternet && !isVpn
        fun matchesRequest(expected: String?, actual: String?): Boolean = expected == null || expected == actual
    }
}
