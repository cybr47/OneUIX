package io.github.soclear.oneuix.common

/**
 * Which Wi-Fi networks currently provide validated internet, for Smart connectivity.
 *
 * Not thread-safe: the hook uses it only on SystemUI's main thread, where its network callback
 * runs. [update] and [remove] return the new "hide cellular icons" value when it changed, or null
 * when nothing needs to be done, so callers touch views only on a real transition.
 */
class SmartConnectivityState<N : Any> {
    private val validated = mutableSetOf<N>()

    val hideCellular: Boolean get() = validated.isNotEmpty()

    fun update(network: N, isValidated: Boolean): Boolean? {
        val before = hideCellular
        if (isValidated) validated.add(network) else validated.remove(network)
        return hideCellular.takeIf { it != before }
    }

    fun remove(network: N): Boolean? = update(network, isValidated = false)
}
