package com.onetapvpn.engine

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import java.util.UUID

internal class FreeTurnProfileTickets(private val clockMillis: () -> Long) {
    private class Ticket(val profile: ServerProfile, val deadline: Long)
    private val tickets = LinkedHashMap<String, Ticket>()

    @Synchronized
    fun issue(profile: ServerProfile): String {
        require(profile.engine == Engine.FREETURN)
        val now = clockMillis()
        tickets.entries.removeAll { it.value.deadline <= now }
        if (tickets.size >= 8) tickets.remove(tickets.keys.first())
        val id = UUID.randomUUID().toString()
        tickets[id] = Ticket(profile.copy(label = "FreeTurn"), now + TTL_MILLIS)
        return id
    }

    @Synchronized
    fun take(id: String): ServerProfile? = tickets.remove(id)
        ?.takeIf { it.deadline > clockMillis() }?.profile

    @Synchronized
    fun discard(id: String) {
        tickets.remove(id)
    }

    companion object {
        const val TTL_MILLIS = 15_000L
    }
}
