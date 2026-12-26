package site.litzs.pulse.widget

import java.util.concurrent.atomic.AtomicBoolean

/** Only the vault writer advances the ticket. It never waits for the launcher under the vault lock. */
internal class BeeWidgetPublication {
    class Ticket

    @Volatile var current = Ticket()
        private set
    private val coverPending = AtomicBoolean()

    fun invalidate(hidden: Boolean, switched: Boolean): Ticket {
        val ticket = Ticket()
        current = ticket
        // A second save may finish before the first callback runs. Keep the pending cover.
        if (hidden || switched) coverPending.set(true)
        return ticket
    }

    @Synchronized fun coverIfNeeded(replace: () -> Unit) {
        if (coverPending.getAndSet(false)) replace()
    }

    @Synchronized fun publish(ticket: Ticket, send: () -> Unit) {
        if (ticket === current) send()
    }
}
