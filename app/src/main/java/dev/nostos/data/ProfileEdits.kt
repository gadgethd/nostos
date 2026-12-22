package dev.nostos.data

import dev.nostos.core.*
import dev.nostos.net.*

/**
 * The uncommitted editor owns the only copies of proposed credentials.
 * Selecting a different destination invalidates the reference, even for
 * two paths on one host. A blank edit means explicit removal.
 */
class KeyEdits private constructor(private val edits: Map<Service?, Edit>) {
    constructor() : this(emptyMap())
    private class Edit(val destination: String, val value: String, val ref: String = uid())
    val dirty get() = edits.isNotEmpty()
    fun without(role: Service?) = KeyEdits(edits - role)
    fun value(role: Service?): String? = edits[role]?.value

    fun change(profile: Profile, role: Service?, value: String): KeyEdits {
        val dest = if (role == null) Destination.parse(profile.base, profile.trusted).base
            else profile.resolve(role).scope.base
        // A test result is bound to the credential reference. Reopening the
        // same pending edit must not give an unchanged key a new identity.
        if (edits[role]?.let { it.destination == dest && it.value == value } == true) return this
        return KeyEdits(edits + (role to Edit(dest, value)))
    }

    private fun reference(role: Service?, base: String, prior: String): String {
        val edit = edits[role] ?: return prior
        requireSafe(edit.destination == base, "The destination changed. Re-enter or remove the edited key.")
        return if (edit.value.isBlank()) "" else edit.ref
    }

    fun prepare(input: Profile, previous: Profile?): Profile {
        val dest = Destination.parse(input.base, input.trusted)
        val prior = previous?.takeIf { it.id == input.id }
        val saved = prior?.takeIf { it.base == dest.base && (it.protocol == input.protocol || edits.containsKey(null)) }?.credential.orEmpty()
        val profile = input.copy(base = dest.base, trusted = dest.plain,
            credential = reference(null, dest.base, saved))
        val routes = profile.settings.overrides.mapValues { (role, override) ->
            val scope = profile.resolve(role).scope
            val same = prior?.settings?.overrides?.get(role)?.takeIf {
                prior.resolve(role).scope.base == scope.base
            }
            override.copy(url = override.url.trim(), trusted = scope.plain,
                credential = reference(role, scope.base, same?.credential.orEmpty()))
        }
        return profile.copy(settings = profile.settings.copy(overrides = routes))
    }

    fun get(destination: String, ref: String, vault: Vault): String {
        val item = edits.values.singleOrNull { it.ref == ref } ?: return vault.get(destination, ref)
        requireSafe(item.destination == destination, "Re-enter the key for this route.")
        return item.value.trim()
    }

    /** Called on the ordered database dispatcher. Roll back new secrets on failed SQLite writes. */
    fun store(db: History, vault: Vault, prepared: Profile, peers: List<Profile>, fork: Boolean): Profile {
        val added = mutableListOf<String>()
        val fresh = try {
            fun seal(ref: String): String {
                val edit = edits.values.singleOrNull { it.ref == ref } ?: return ref
                return vault.put(edit.destination, edit.value.trim()).also(added::add)
            }
            val routes = prepared.settings.overrides.mapValues { (_, r) -> r.copy(credential = seal(r.credential)) }
            val saved = prepared.copy(credential = seal(prepared.credential), settings = prepared.settings.copy(overrides = routes))
            val live = if (fork) saved.reidentify() else saved
            val checks = prepared.currentChecks(peers).mapNotNull { check ->
                val p = live.provider(check.service, peers) ?: return@mapNotNull null
                check.copy(binding = p.binding(check.service, live.settings.voice))
            }
            live.copy(settings = live.settings.copy(checks = checks)).also(db::save)
        } catch (e: Exception) {
            added.forEach { runCatching { vault.delete(it) } }
            throw e
        }
        peers.find { it.id == fresh.id }?.let { old ->
            vault.forgetUnused(old, peers.filterNot { it.id == fresh.id } + fresh)
        }
        return fresh
    }
}

private fun Profile.reidentify(): Profile {
    val next = uid()
    fun remap(ref: String) = if (id == ref) next else ref
    val v = settings.voice
    return copy(id = next, settings = settings.copy(voice = v.copy(
        stt = remap(v.stt), tts = remap(v.tts), realtime = remap(v.realtime),
        prewarm = v.prewarm.map { it.copy(profileId = remap(it.profileId)) }.toSet()
    )))
}

private fun Profile.references() = listOf(credential, settings.tools.firecrawlCredential, settings.tools.parallelCredential) + settings.tools.connections.map { it.credential } +
    settings.overrides.values.map { it.credential }

fun Vault.forgetUnused(old: Profile, remaining: List<Profile>) {
    val retained = remaining.flatMap { it.references() }.toSet()
    old.references().filter { it.isNotEmpty() && it !in retained }.forEach { ref -> runCatching { delete(ref) } }
}
