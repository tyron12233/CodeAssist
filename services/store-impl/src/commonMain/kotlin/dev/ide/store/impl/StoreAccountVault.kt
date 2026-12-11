// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.store.impl

import dev.ide.platform.JsonReader
import dev.ide.store.StoreAccount
import dev.ide.store.impl.platform.StoreLock

/**
 * The accounts saved on this device, and which one is in use, kept in the one value a [StoreTokenStore] holds.
 *
 * Every host already seals that value where a credential belongs (the Android Keystore, the iOS keychain, a
 * private file on desktop), so the saved accounts are written there as one JSON document rather than each
 * host growing a second place to keep credentials.
 *
 * **Each account's refresh token lives in its own slot, keyed by user id, and is only ever written once the
 * account it belongs to is known.** Supabase rotates refresh tokens: every exchange spends the old one. So the
 * slot of the account in use is rewritten on every refresh, and a token that arrives before its account is
 * known (a sign-in completing) cannot be written over the account in use: that would leave the account the
 * user switched away from with a token for somebody else.
 *
 * A value that is not JSON is the single token every build wrote before accounts could be saved. It is read
 * as an [orphan]: the token in use, with no account yet. The first exchange learns whose it is and moves it
 * into that account's slot, so an update signs nobody out.
 */
internal class StoreAccountVault(private val store: StoreTokenStore) {

    /** One saved account: its refresh token, and enough of its profile to list it without a network call. */
    data class Saved(
        val userId: String,
        val refresh: String,
        val email: String? = null,
        val handle: String? = null,
        val displayName: String? = null,
        val avatarUrl: String? = null,
        val verified: Boolean = false,
        val isAdmin: Boolean = false,
    ) {
        fun toAccount() = StoreAccount(userId, email, handle, displayName, avatarUrl, verified, isAdmin)
    }

    private data class State(
        val active: String? = null,
        /** The token in use when its account is not known yet (see the class doc). Only ever set with no [active]. */
        val orphan: String? = null,
        val accounts: List<Saved> = emptyList(),
    )

    private val lock = StoreLock()

    /** The last value read or written, with what it parsed to: read on every authenticated call. */
    private var cache: Pair<String?, State>? = null

    /** The refresh token of the account in use, or null when none is. */
    fun activeToken(): String? = lock.withLock {
        val s = state()
        s.active?.let { id -> s.accounts.firstOrNull { it.userId == id }?.refresh } ?: s.orphan
    }

    fun activeId(): String? = lock.withLock { state().active }

    fun saved(): List<Saved> = lock.withLock { state().accounts }

    fun tokenOf(userId: String): String? = lock.withLock { state().accounts.firstOrNull { it.userId == userId }?.refresh }

    /** Whether anything is saved at all: a token in use, or an account to switch to. */
    fun isEmpty(): Boolean = lock.withLock { state().let { it.orphan == null && it.accounts.isEmpty() } }

    /**
     * Save [refresh] as [account]'s token and make it the account in use.
     *
     * An account already saved keeps its place in the list and its profile, which [account] only overwrites
     * where it knows better: a session knows the email and avatar, not the publisher handle.
     */
    fun put(account: StoreAccount, refresh: String) = lock.withLock {
        val s = state()
        val old = s.accounts.firstOrNull { it.userId == account.userId }
        val next = Saved(
            userId = account.userId,
            refresh = refresh,
            email = account.email ?: old?.email,
            handle = account.handle ?: old?.handle,
            displayName = account.displayName ?: old?.displayName,
            avatarUrl = account.avatarUrl ?: old?.avatarUrl,
            verified = if (account.handle != null) account.verified else old?.verified ?: false,
            isAdmin = if (account.handle != null) account.isAdmin else old?.isAdmin ?: false,
        )
        val accounts = if (old == null) s.accounts + next else s.accounts.map { if (it.userId == account.userId) next else it }
        save(State(active = account.userId, orphan = null, accounts = accounts))
    }

    /**
     * Put [next] wherever [spent] was, for an exchange that spent a token without saying whose it was.
     *
     * Rare (a session response always names its user), but the old token is dead either way, and the new one
     * is the only way back into that account.
     */
    fun replace(spent: String, next: String) = lock.withLock {
        val s = state()
        when {
            s.orphan == spent -> save(s.copy(orphan = next))
            s.accounts.any { it.refresh == spent } ->
                save(s.copy(accounts = s.accounts.map { if (it.refresh == spent) it.copy(refresh = next) else it }))
        }
    }

    /** Record what the profile read learned about [account], for the list. Its token is left alone. */
    fun noteProfile(account: StoreAccount) = lock.withLock {
        val s = state()
        if (s.accounts.none { it.userId == account.userId }) return@withLock
        save(
            s.copy(
                accounts = s.accounts.map {
                    if (it.userId != account.userId) it
                    else it.copy(
                        email = account.email ?: it.email,
                        handle = account.handle ?: it.handle,
                        displayName = account.displayName ?: it.displayName,
                        avatarUrl = account.avatarUrl ?: it.avatarUrl,
                        verified = account.verified,
                        isAdmin = account.isAdmin,
                    )
                },
            ),
        )
    }

    /** Make [userId] the account in use (null: none). Does nothing for an account that is not saved. */
    fun activate(userId: String?) = lock.withLock {
        val s = state()
        if (userId != null && s.accounts.none { it.userId == userId }) return@withLock
        save(s.copy(active = userId, orphan = if (userId != null) null else s.orphan))
    }

    /** Forget the account in use: it is no longer saved, and none is in use. */
    fun dropActive() = lock.withLock {
        val s = state()
        save(State(active = null, orphan = null, accounts = s.accounts.filter { it.userId != s.active }))
    }

    /** Forget whichever account [token] belongs to: the server refused it, so it is no way back in. */
    fun dropToken(token: String) = lock.withLock {
        val s = state()
        val owner = s.accounts.firstOrNull { it.refresh == token }?.userId
        save(
            State(
                active = s.active.takeIf { it != owner },
                orphan = s.orphan.takeIf { it != token },
                accounts = s.accounts.filter { it.refresh != token },
            ),
        )
    }

    /** Forget [userId]. If it was the account in use, none is now. */
    fun drop(userId: String) = lock.withLock {
        val s = state()
        save(State(active = s.active.takeIf { it != userId }, orphan = s.orphan, accounts = s.accounts.filter { it.userId != userId }))
    }

    // ---- storage ----

    private fun state(): State {
        val raw = store.read()?.takeIf { it.isNotBlank() }
        cache?.let { (from, parsed) -> if (from == raw) return parsed }
        return parse(raw).also { cache = raw to it }
    }

    private fun save(s: State) {
        val raw = if (s.active == null && s.orphan == null && s.accounts.isEmpty()) null else encode(s)
        store.write(raw)
        cache = raw to s
    }

    companion object {
        private const val VERSION = 1

        private fun parse(raw: String?): State {
            if (raw == null) return State()
            // Every build before saved accounts wrote the bare refresh token here.
            if (!raw.trimStart().startsWith("{")) return State(orphan = raw.trim())
            val json = JsonReader.parseOrNull(raw) ?: return State()
            val accounts = JsonReader.arr(JsonReader.obj(json)?.get("accounts")).mapNotNull { a ->
                val id = JsonReader.str(a, "userId") ?: return@mapNotNull null
                val refresh = JsonReader.str(a, "refresh")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Saved(
                    userId = id,
                    refresh = refresh,
                    email = JsonReader.str(a, "email"),
                    handle = JsonReader.str(a, "handle"),
                    displayName = JsonReader.str(a, "displayName"),
                    avatarUrl = JsonReader.str(a, "avatarUrl"),
                    verified = JsonReader.bool(a, "verified"),
                    isAdmin = JsonReader.bool(a, "isAdmin"),
                )
            }.distinctBy { it.userId }
            val active = JsonReader.str(json, "active")?.takeIf { id -> accounts.any { it.userId == id } }
            val orphan = JsonReader.str(json, "orphan")?.takeIf { active == null && it.isNotBlank() }
            return State(active, orphan, accounts)
        }

        private fun encode(s: State): String = buildString {
            val str = { v: String? -> if (v == null) "null" else SupabaseStoreSource.jsonStr(v) }
            append("{\"v\":").append(VERSION)
            append(",\"active\":").append(str(s.active))
            append(",\"orphan\":").append(str(s.orphan))
            append(",\"accounts\":[")
            s.accounts.forEachIndexed { i, a ->
                if (i > 0) append(',')
                append("{\"userId\":").append(str(a.userId))
                append(",\"refresh\":").append(str(a.refresh))
                append(",\"email\":").append(str(a.email))
                append(",\"handle\":").append(str(a.handle))
                append(",\"displayName\":").append(str(a.displayName))
                append(",\"avatarUrl\":").append(str(a.avatarUrl))
                append(",\"verified\":").append(a.verified)
                append(",\"isAdmin\":").append(a.isAdmin)
                append('}')
            }
            append("]}")
        }
    }
}
