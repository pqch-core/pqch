// Copyright (c) 2026 The PQCH developers
// Distributed under the MIT software license, see the accompanying
// file COPYING or http://www.opensource.org/licenses/mit-license.php.

package org.pqch.wallet

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode

const val COIN = 100_000_000L

/** Unused addresses in a row after which a branch is considered fully scanned (as most wallets do). */
const val GAP_LIMIT = 20

/** At most this many extra history pages (25 transactions each) per address when looking for young coins. */
const val MAX_HISTORY_PAGES = 40

/** Coins joined per transaction ("Join coins"): each hybrid input is ~1 kvB, so ~50 kvB, half the standard size. */
const val JOIN_BATCH = 50

/** With the recovery key (SLH-DSA, ~2 kvB per input) fewer coins per transaction. */
const val JOIN_BATCH_RECOVERY = 20

/**
 * At most this many joining transactions at a time (950 coins); the rest can be joined afterwards. One less than
 * GAP_LIMIT: even if a whole round never confirms, the next round's addresses are still found by the sync.
 */
const val JOIN_MAX_TXS = 19

/** The coins of each joining transaction: smallest first, at most `per` each, never a lone coin. */
fun joinBatches(coins: List<Coin>, per: Int): List<List<Coin>> =
    coins.sortedBy { it.value }.chunked(per).filter { it.size >= 2 }.take(JOIN_MAX_TXS)

/** From this many spendable coins the main screen offers to join them. */
const val JOIN_SUGGEST = 20

/** How far past an account's first unused address the change of a payment request may go (the app scans 20). */
const val REQUEST_CHANGE_MARGIN = 10

/** The largest transaction the network relays (MAX_STANDARD_TX_WEIGHT / 4). */
const val MAX_STANDARD_VSIZE = 100_000L

data class Coin(
    val txid: String,
    val vout: Int,
    val value: Long,
    val branch: Int,
    val index: Int,
    val confirmed: Boolean,
    val immature: Boolean,
)

data class HistoryItem(
    val txid: String,
    val net: Long,          // what the wallet gained (> 0) or lost (< 0, fee included)
    val confirmed: Boolean,
    val time: Long?,        // block time, seconds
    val mined: Boolean,
)

data class WalletState(
    val confirmed: Long,
    val pending: Long,
    val immature: Long,
    val coins: List<Coin>,
    val history: List<HistoryItem>,
    val receiveAddress: String,
    val changeIndex: Int,
    val tipHeight: Int,
    /** Set when the state comes from the copy saved on the phone (seconds), while the real one loads. */
    val savedAt: Long? = null,
)

/** Reads the wallet's coins and history from the explorer API. Addresses are derived by the core. */
class WalletSync(private val keys: Keys, private val api: Api, private val coinbaseMaturity: Int) {
    private val derived = HashMap<Pair<Int, Int>, List<String>>() // (branch, batch start) → addresses

    private fun batch(branch: Int, from: Int): List<String> =
        derived.getOrPut(branch to from) { Core.addresses(keys, branch, from, GAP_LIMIT) }

    fun sync(): WalletState {
        val tip = api.get("/blocks/tip/height").trim().toInt()
        val mine = HashMap<String, Pair<Int, Int>>() // address → (branch, index)
        val used = ArrayList<String>()
        var receiveAddress = ""
        var changeIndex = 0
        for (branch in 0..1) {
            var from = 0
            var gap = 0
            var firstUnused = -1
            while (gap < GAP_LIMIT) {
                val addrs = batch(branch, from)
                for ((i, a) in addrs.withIndex()) {
                    val index = from + i
                    mine[a] = branch to index
                    val info = JSONObject(api.get("/address/$a"))
                    val txs = info.getJSONObject("chain_stats").getInt("tx_count") +
                        info.getJSONObject("mempool_stats").getInt("tx_count")
                    if (txs > 0) {
                        used.add(a)
                        gap = 0
                        firstUnused = -1
                    } else {
                        if (firstUnused < 0) firstUnused = index
                        if (++gap >= GAP_LIMIT) break
                    }
                }
                from += GAP_LIMIT
            }
            if (branch == 0) receiveAddress = batch(0, firstUnused / GAP_LIMIT * GAP_LIMIT)[firstUnused % GAP_LIMIT]
            else changeIndex = firstUnused
        }

        // Transactions and coins of the used addresses.
        val txs = LinkedHashMap<String, JSONObject>()
        val coins = ArrayList<Coin>()
        for (a in used) {
            val list = JSONArray(api.get("/address/$a/txs"))
            var lastChain: String? = null
            var oldest = Int.MAX_VALUE
            for (i in 0 until list.length()) {
                val tx = list.getJSONObject(i)
                txs[tx.getString("txid")] = tx
                val st = tx.getJSONObject("status")
                if (st.optBoolean("confirmed")) {
                    lastChain = tx.getString("txid")
                    oldest = minOf(oldest, st.getInt("block_height"))
                }
            }
            val utxos = JSONArray(api.get("/address/$a/utxo"))
            // The young coins (they may be immature rewards) need their transaction. A miner's address has
            // dozens of them: read the address history 25 transactions a page, newest first, down to the
            // coinbase maturity, instead of one request per coin.
            val firstMature = tip - coinbaseMaturity + 1
            val youngMissing = (0 until utxos.length()).map { utxos.getJSONObject(it) }.filter { u ->
                val st = u.getJSONObject("status")
                st.optBoolean("confirmed") && st.getInt("block_height") > firstMature && u.getString("txid") !in txs
            }.map { it.getString("txid") }.toMutableSet()
            var pages = 0
            while (youngMissing.isNotEmpty() && lastChain != null && oldest > firstMature && pages < MAX_HISTORY_PAGES) {
                val page = JSONArray(api.get("/address/$a/txs/chain/$lastChain"))
                if (page.length() == 0) break
                pages++
                for (i in 0 until page.length()) {
                    val tx = page.getJSONObject(i)
                    val id = tx.getString("txid")
                    txs[id] = tx
                    youngMissing.remove(id)
                    lastChain = id
                    oldest = minOf(oldest, tx.getJSONObject("status").optInt("block_height", oldest))
                }
            }
            val (branch, index) = mine.getValue(a)
            for (i in 0 until utxos.length()) {
                val u = utxos.getJSONObject(i)
                val txid = u.getString("txid")
                val status = u.getJSONObject("status")
                val confirmed = status.optBoolean("confirmed")
                val depth = if (confirmed) tip - status.getInt("block_height") + 1 else 0
                // Only a coin younger than the coinbase maturity can be immature: just for those, look at the
                // transaction (one request each). A miner's address holds one coin per block found, so asking for
                // every coin made hundreds of requests and the server answered 429 (too many requests).
                val immature = confirmed && depth < coinbaseMaturity &&
                    isCoinbase(txs[txid] ?: JSONObject(api.get("/tx/$txid")).also { txs[txid] = it })
                coins.add(Coin(txid, u.getInt("vout"), u.getLong("value"), branch, index, confirmed, immature = immature))
            }
        }

        val history = txs.values.map { tx ->
            var received = 0L
            var sent = 0L
            val vout = tx.getJSONArray("vout")
            for (i in 0 until vout.length()) {
                val o = vout.getJSONObject(i)
                if (o.optString("scriptpubkey_address") in mine) received += o.getLong("value")
            }
            val vin = tx.getJSONArray("vin")
            for (i in 0 until vin.length()) {
                val prev = vin.getJSONObject(i).optJSONObject("prevout") ?: continue
                if (prev.optString("scriptpubkey_address") in mine) sent += prev.getLong("value")
            }
            val status = tx.getJSONObject("status")
            HistoryItem(
                txid = tx.getString("txid"),
                net = received - sent,
                confirmed = status.optBoolean("confirmed"),
                time = if (status.has("block_time")) status.getLong("block_time") else null,
                mined = isCoinbase(tx),
            )
        }.sortedWith(compareBy<HistoryItem> { it.confirmed }.thenByDescending { it.time ?: Long.MAX_VALUE })

        return WalletState(
            confirmed = coins.filter { it.confirmed && !it.immature }.sumOf { it.value },
            pending = coins.filter { !it.confirmed }.sumOf { it.value },
            immature = coins.filter { it.immature }.sumOf { it.value },
            coins = coins,
            history = history,
            receiveAddress = receiveAddress,
            changeIndex = changeIndex,
            tipHeight = tip,
        )
    }

    private fun isCoinbase(tx: JSONObject): Boolean {
        val vin = tx.getJSONArray("vin")
        return vin.length() > 0 && vin.getJSONObject(0).optBoolean("is_coinbase")
    }
}

/** Fee rates in quanta per vB: the explorer's mempool backend if there is one, else the index's own
 *  estimates (pqch-electrs `/fee-estimates`, blocks → rate), else sane minimums. */
data class FeeRates(val fast: Double, val normal: Double, val economy: Double)

fun fetchFees(api: Api): FeeRates = try {
    val j = JSONObject(api.get("/v1/fees/recommended"))
    FeeRates(
        fast = j.optDouble("fastestFee", 2.0).coerceAtLeast(1.0),
        normal = j.optDouble("halfHourFee", 1.0).coerceAtLeast(1.0),
        economy = j.optDouble("economyFee", 1.0).coerceAtLeast(1.0),
    )
} catch (e: Exception) {
    try {
        val j = JSONObject(api.get("/fee-estimates"))
        // 1 block is a minute on PQCH: 1 / 30 / 144 blocks for fast / normal / economy.
        fun at(blocks: Int, fallback: Double): Double {
            val k = j.keys().asSequence().mapNotNull { it.toIntOrNull() }.filter { it >= blocks }.minOrNull()
            return (if (k == null) fallback else j.optDouble(k.toString(), fallback)).coerceAtLeast(1.0)
        }
        FeeRates(fast = at(1, 2.0), normal = at(30, 1.0), economy = at(144, 1.0))
    } catch (e2: Exception) {
        FeeRates(2.0, 1.0, 1.0)
    }
}

/** 123456789 → "1.23456789". */
fun formatPqch(quanta: Long): String =
    BigDecimal.valueOf(quanta).movePointLeft(8).setScale(8, RoundingMode.UNNECESSARY).toPlainString()

/** "1.5" → 150000000; null if not a valid amount (more than 8 decimals, negative, …). */
fun parsePqch(text: String): Long? = try {
    val v = BigDecimal(text.trim().replace(',', '.'))
    if (v.signum() <= 0 || v.scale() > 8) null else v.movePointRight(8).longValueExact()
} catch (e: Exception) {
    null
}

/**
 * A QR code from the Send screen's camera reader: a bare address, or a payment link
 * "pqch:<address>?amount=1.5" (also "bitcoin:"-style links from other wallets' QR generators).
 * Addresses printed in capitals (smaller QR codes) are lower-cased. Returns null if there is no
 * address-like text; the address itself is then checked like a typed one.
 */
fun parsePaymentQr(text: String): Pair<String, String?>? {
    var t = text.trim()
    val colon = t.indexOf(':')
    if (colon in 1..10 && t.substring(0, colon).all { it.isLetter() }) t = t.substring(colon + 1).removePrefix("//")
    val q = t.indexOf('?')
    val address = (if (q >= 0) t.substring(0, q) else t).trim()
    if (address.isEmpty() || address.length > 120 || !address.all { it.isLetterOrDigit() }) return null
    val amount = if (q < 0) null else t.substring(q + 1).split('&')
        .map { it.split('=', limit = 2) }
        .firstOrNull { it.size == 2 && it[0].equals("amount", ignoreCase = true) }?.get(1)
        ?.takeIf { parsePqch(it) != null }
    return (if (address == address.uppercase()) address.lowercase() else address) to amount
}

// ---------- the state saved on the phone ----------

/**
 * The last balance, kept on the phone so that it shows at once when the wallet opens, while the real one
 * loads. Encrypted with a key derived from the recovery words: unreadable until the wallet is unlocked.
 * Not used to pay: a payment waits for the fresh state.
 */
object StateCache {
    private fun key(keys: Keys): javax.crypto.spec.SecretKeySpec {
        val d = java.security.MessageDigest.getInstance("SHA-256")
        d.update("PQCH/android/state-cache/v1\n".toByteArray())
        d.update(keys.mnemonic.toByteArray())
        d.update(0)
        d.update(keys.passphrase.toByteArray())
        return javax.crypto.spec.SecretKeySpec(d.digest(), "AES")
    }

    fun encode(s: WalletState, keys: Keys): String {
        val j = JSONObject()
            .put("confirmed", s.confirmed).put("pending", s.pending).put("immature", s.immature)
            .put("receive", s.receiveAddress).put("change", s.changeIndex).put("tip", s.tipHeight)
            .put("saved", System.currentTimeMillis() / 1000)
            .put("coins", JSONArray(s.coins.map {
                JSONObject().put("t", it.txid).put("v", it.vout).put("a", it.value).put("b", it.branch)
                    .put("i", it.index).put("c", it.confirmed).put("m", it.immature)
            }))
            .put("history", JSONArray(s.history.take(100).map {
                JSONObject().put("t", it.txid).put("n", it.net).put("c", it.confirmed).put("m", it.mined)
                    .apply { if (it.time != null) put("w", it.time) }
            }))
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key(keys))
        val out = cipher.iv + cipher.doFinal(j.toString().toByteArray())
        return android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP)
    }

    fun decode(text: String, keys: Keys): WalletState? = try {
        val data = android.util.Base64.decode(text, android.util.Base64.NO_WRAP)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key(keys), javax.crypto.spec.GCMParameterSpec(128, data, 0, 12))
        val j = JSONObject(String(cipher.doFinal(data, 12, data.size - 12)))
        val coins = j.getJSONArray("coins")
        val hist = j.getJSONArray("history")
        WalletState(
            confirmed = j.getLong("confirmed"), pending = j.getLong("pending"), immature = j.getLong("immature"),
            coins = (0 until coins.length()).map { coins.getJSONObject(it) }.map {
                Coin(it.getString("t"), it.getInt("v"), it.getLong("a"), it.getInt("b"), it.getInt("i"), it.getBoolean("c"), it.getBoolean("m"))
            },
            history = (0 until hist.length()).map { hist.getJSONObject(it) }.map {
                HistoryItem(it.getString("t"), it.getLong("n"), it.getBoolean("c"), if (it.has("w")) it.getLong("w") else null, it.getBoolean("m"))
            },
            receiveAddress = j.getString("receive"), changeIndex = j.getInt("change"), tipHeight = j.getInt("tip"),
            savedAt = j.getLong("saved"),
        )
    } catch (e: Exception) {
        null // another wallet's copy, or damaged: ignore it
    }
}
