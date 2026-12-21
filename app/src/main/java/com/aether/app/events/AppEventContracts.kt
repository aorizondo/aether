package com.aether.app.events

import com.aether.app.automation.AutomationEventInput
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Built-in app events for event-triggered automations (repowiki/81-app-events.md). They use the
 * reserved event server [SERVER] with the existing event trigger, approval and watch machinery.
 */
object AppEvents {
    const val SERVER = "aether"
    /** Automation-caused events deeper than this are never published, which bounds A→B→A chains. */
    const val MAX_DEPTH = 2
    const val MAX_DATA_BYTES = 4096

    const val RUN_FINISHED = "run.finished"
    const val RUN_FAILED = "run.failed"
    const val AUTOMATION_FINISHED = "automation.finished"
    const val DEVICE_CHARGING = "device.charging"
    const val DEVICE_NETWORK = "device.network"

    /** The causal depth carried by an app event; 0 for anything that is not an app event. */
    fun depthOf(input: AutomationEventInput): Int {
        if (input.server != SERVER) return 0
        val data = runCatching { input.data.jsonObject }.getOrNull() ?: return 0
        return (data["depth"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0
    }

    /** True when [input] is the receiving automation's own `automation.finished`, which it never receives. */
    fun excludes(automationId: String, input: AutomationEventInput): Boolean {
        if (input.server != SERVER || input.event != AUTOMATION_FINISHED) return false
        val data = runCatching { input.data.jsonObject }.getOrNull() ?: return false
        return runCatching { data["automationId"]?.jsonPrimitive?.content }.getOrNull() == automationId
    }
}

/** One app event before it gets an id. [data] must already include `depth`. */
data class AppEvent(val name: String, val data: JsonObject, val depth: Int)

/** Publishes app events. Implementations never block, suspend or throw. */
fun interface AppEventEmitter {
    fun emit(event: AppEvent)

    companion object {
        val None = AppEventEmitter {}
    }
}
