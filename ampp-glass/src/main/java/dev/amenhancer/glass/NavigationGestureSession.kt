package dev.amenhancer.glass

/** The live panel's pointer token. A semantic or external choice takes ownership immediately. */
internal class NavigationGestureSession {
    private var generation = 0L
    private var activeToken: Long? = null

    fun begin(): Long = (++generation).also { activeToken = it }

    fun owns(token: Long): Boolean = activeToken == token

    fun finish(token: Long): Boolean {
        if (!owns(token)) return false
        activeToken = null
        return true
    }

    /** Clear ownership before cleanup, so an old UP/finally cannot finish this gesture twice. */
    fun interrupt(onInterrupted: () -> Unit): Boolean {
        val token = activeToken ?: return false
        if (!finish(token)) return false
        onInterrupted()
        return true
    }
}
