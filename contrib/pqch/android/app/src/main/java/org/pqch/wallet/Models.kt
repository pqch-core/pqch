// Copyright (c) 2026 The PQCH developers
// Distributed under the MIT software license, see the accompanying
// file COPYING or http://www.opensource.org/licenses/mit-license.php.

package org.pqch.wallet

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/*
 * Ready-made accounts (contrib/pqch/MODELOS.md): vault, inheritance and family (2 of 3). The core
 * (libpqchwallet) builds the addresses and signs; this file keeps the accounts on the phone and
 * reads their coins from the explorer API.
 */

enum class ModelType(val id: String, val title: String) {
    VAULT("vault", "Vault"),
    INHERITANCE("inheritance", "Inheritance"),
    FAMILY("family", "Family (2 of 3)");

    companion object {
        fun of(id: String) = entries.first { it.id == id }
    }
}

/** An account saved on this phone: the contract text (public keys only) and which key cards are ours. */
data class ModelAccount(
    val id: String,
    val type: ModelType,
    val label: String,
    val contract: String,
    val fingerprint: String,
    val mine: List<Int>,         // positions of our key cards in the contract
    val waitSeconds: Long,
) {
    fun json(): JSONObject = JSONObject()
        .put("id", id).put("type", type.id).put("label", label).put("contract", contract)
        .put("fingerprint", fingerprint).put("mine", JSONArray(mine)).put("wait_seconds", waitSeconds)

    /** Our role, in words. */
    val role: String
        get() = when (type) {
            ModelType.VAULT -> if (0 in mine) "daily key (this phone pays)" else "emergency key (this phone can take everything out)"
            ModelType.INHERITANCE -> if (0 in mine) "owner" else "heir"
            ModelType.FAMILY -> "member ${mine.firstOrNull()?.plus(1) ?: "?"} of 3"
        }

    /** The first position: what we sign as (position 0 is the daily key / owner). */
    val me: Int get() = mine.first()

    companion object {
        fun from(j: JSONObject): ModelAccount {
            val m = j.getJSONArray("mine")
            return ModelAccount(
                id = j.getString("id"), type = ModelType.of(j.getString("type")), label = j.getString("label"),
                contract = j.getString("contract"), fingerprint = j.getString("fingerprint"),
                mine = (0 until m.length()).map { m.getInt(it) }, waitSeconds = j.optLong("wait_seconds"),
            )
        }
    }
}

/** The accounts of each network, in the app's private preferences (no secrets: public keys and labels). */
class ModelStore(context: Context) {
    private val prefs = context.getSharedPreferences("pqch_models", Context.MODE_PRIVATE)

    fun list(network: String): List<ModelAccount> {
        val a = JSONArray(prefs.getString("accounts_$network", "[]"))
        return (0 until a.length()).map { ModelAccount.from(a.getJSONObject(it)) }
    }

    fun save(network: String, account: ModelAccount) {
        val all = list(network).filter { it.id != account.id } + account
        prefs.edit().putString("accounts_$network", JSONArray(all.map { it.json() }).toString()).apply()
    }

    fun remove(network: String, id: String) {
        val all = list(network).filter { it.id != id }
        prefs.edit().putString("accounts_$network", JSONArray(all.map { it.json() }).toString()).apply()
    }

    /** Next unused key card number: each account gets its own card, so accounts cannot be linked. */
    fun nextCard(network: String): Int = prefs.getInt("card_next_$network", 0)

    fun cardUsed(network: String, index: Int) {
        if (index >= nextCard(network)) prefs.edit().putInt("card_next_$network", index + 1).apply()
    }

    fun wipe() = prefs.edit().clear().apply()
}

// ---------- core calls ----------

object ModelCore {
    private fun run(method: String, params: JSONObject): Any {
        val reply = JSONObject(Core.call(method, params.toString()))
        if (!reply.optBoolean("ok")) throw CoreException(reply.optString("error", "unknown error"))
        return reply.get("result")
    }

    private fun with(keys: Keys?, p: JSONObject): JSONObject {
        if (keys != null) p.put("mnemonic", keys.mnemonic).put("passphrase", keys.passphrase)
        return p
    }

    fun keyCard(keys: Keys, index: Int): JSONObject =
        run("key_card", with(keys, JSONObject().put("index", index))) as JSONObject

    fun create(type: ModelType, cards: List<String>, waitDays: Int?): JSONObject {
        val p = JSONObject().put("type", type.id).put("cards", JSONArray(cards))
        if (waitDays != null) p.put("wait_days", waitDays)
        return run("contract_create", p) as JSONObject
    }

    fun info(contract: String, keys: Keys?): JSONObject =
        run("contract_info", with(keys, JSONObject().put("contract", contract))) as JSONObject

    fun addresses(contract: String, from: Int, count: Int): List<String> {
        val list = run("contract_addresses", JSONObject().put("contract", contract).put("from", from).put("count", count)) as JSONArray
        return (0 until list.length()).map { list.getJSONObject(it).getString("address") }
    }

    fun spend(keys: Keys, request: JSONObject): JSONObject = run("contract_spend", with(keys, request)) as JSONObject

    /** `maxChange`: the highest account address index the change may go to (beyond it this phone would not see it). */
    fun requestInfo(contract: String, request: String, keys: Keys, maxChange: Int): JSONObject =
        run("request_info", with(keys, JSONObject().put("contract", contract).put("request", request).put("max_change_index", maxChange))) as JSONObject

    fun requestSign(contract: String, request: String, keys: Keys, maxChange: Int): JSONObject =
        run("request_sign", with(keys, JSONObject().put("contract", contract).put("request", request).put("max_change_index", maxChange))) as JSONObject
}

// ---------- coins of an account ----------

data class ModelCoin(val txid: String, val vout: Int, val value: Long, val index: Int, val confirmed: Boolean, val time: Long?)

data class ModelState(
    val confirmed: Long,
    val pending: Long,
    val coins: List<ModelCoin>,
    val receiveAddress: String,
    val nextIndex: Int,        // first unused address (receive, change, renewal)
) {
    /** Inheritance: when the oldest confirmed coin can be claimed by the heir (seconds), or null. */
    fun claimableFrom(waitSeconds: Long): Long? =
        coins.filter { it.confirmed && it.time != null }.minOfOrNull { it.time!! }?.plus(waitSeconds)

    /** Inheritance: the first moment some coin becomes claimable (the owner must renew before). */
    fun renewBy(waitSeconds: Long): Long? = claimableFrom(waitSeconds)
}

/**
 * The account's coins: its addresses (one list, receive and change alike) are scanned until
 * GAP_LIMIT unused ones in a row, like the wallet's own.
 */
class ModelSync(private val account: ModelAccount, private val api: Api) {
    fun sync(): ModelState {
        val used = ArrayList<Pair<String, Int>>()
        var from = 0
        var gap = 0
        var firstUnused = -1
        var firstUnusedAddress = ""
        while (gap < GAP_LIMIT) {
            val addrs = ModelCore.addresses(account.contract, from, GAP_LIMIT)
            for ((i, a) in addrs.withIndex()) {
                val index = from + i
                val info = JSONObject(api.get("/address/$a"))
                val txs = info.getJSONObject("chain_stats").getInt("tx_count") +
                    info.getJSONObject("mempool_stats").getInt("tx_count")
                if (txs > 0) {
                    used.add(a to index)
                    gap = 0
                    firstUnused = -1
                } else {
                    if (firstUnused < 0) {
                        firstUnused = index
                        firstUnusedAddress = a
                    }
                    if (++gap >= GAP_LIMIT) break
                }
            }
            from += GAP_LIMIT
        }
        val coins = ArrayList<ModelCoin>()
        for ((a, index) in used) {
            val utxos = JSONArray(api.get("/address/$a/utxo"))
            for (i in 0 until utxos.length()) {
                val u = utxos.getJSONObject(i)
                val status = u.getJSONObject("status")
                val confirmed = status.optBoolean("confirmed")
                coins.add(
                    ModelCoin(
                        u.getString("txid"), u.getInt("vout"), u.getLong("value"), index, confirmed,
                        if (confirmed && status.has("block_time")) status.getLong("block_time") else null,
                    )
                )
            }
        }
        return ModelState(
            confirmed = coins.filter { it.confirmed }.sumOf { it.value },
            pending = coins.filter { !it.confirmed }.sumOf { it.value },
            coins = coins,
            receiveAddress = firstUnusedAddress,
            nextIndex = firstUnused,
        )
    }
}

fun ModelState.utxosJson(onlyConfirmed: Boolean = false): JSONArray = JSONArray(
    coins.filter { !onlyConfirmed || it.confirmed }.map {
        JSONObject().put("txid", it.txid).put("vout", it.vout).put("value", it.value).put("index", it.index)
    }
)

/** The waiting times offered for an inheritance (BIP68 allows at most 388 days). */
val INHERITANCE_WAITS = listOf(90 to "3 months", 180 to "6 months", 365 to "1 year")

/** The shortest inheritance wait the app accepts in a contract made by someone else (testnet: 1 day, for tests). */
fun minInheritanceDays(network: String): Int = if (network == "main") 90 else 1

fun daysText(seconds: Long): String {
    val days = seconds / 86400
    return if (days >= 360) "about ${(days + 15) / 30} months" else "$days days"
}
