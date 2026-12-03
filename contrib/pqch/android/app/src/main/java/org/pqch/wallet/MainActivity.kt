// Copyright (c) 2026 The PQCH developers
// Distributed under the MIT software license, see the accompanying
// file COPYING or http://www.opensource.org/licenses/mit-license.php.

package org.pqch.wallet

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : ComponentActivity() {
    private lateinit var model: AppModel

    // Camera QR reader (Send screen). The reader is a separate screen, so the wallet is not locked
    // while it is open; if the person leaves from the reader, it locks on return after 2 minutes.
    private val scanLauncher: ActivityResultLauncher<ScanOptions> = registerForActivityResult(ScanContract()) { r ->
        model.scanFinished(r.contents)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No screenshots, no screen recording, no preview in the recent apps list: the words and
        // balances are never captured.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        model = AppModel(Vault(applicationContext), ModelStore(applicationContext))
        // Key cards, contracts and payment requests are long texts: they go out through the phone's
        // share menu (messages, e-mail…). They hold no secret.
        model.share = { text ->
            model.sharing = true
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
        }
        model.launchScanner = {
            scanLauncher.launch(
                ScanOptions()
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Point the camera at a PQCH address")
                    .setBeepEnabled(false)
                    .setOrientationLocked(false)
                    .addExtra(Intents.Scan.SCAN_TYPE, Intents.Scan.MIXED_SCAN)
            )
        }
        setContent { PqchTheme { App(model) } }
    }

    override fun onStart() {
        super.onStart()
        model.checkScanTimeout()
        model.sharing = false
    }

    override fun onStop() {
        super.onStop()
        // Leaving the app locks the wallet: the words are forgotten until the PIN is entered again.
        // Opening the QR reader is not leaving the app.
        if (!model.scanning && !model.sharing) model.lock()
    }
}

/** What the node answers to a hybrid spend once the ML-DSA emergency soft fork is active. */
const val MLDSA_DISABLED = "ML-DSA signatures are disabled"

const val RECOVERY_NOTICE = "The PQCH network has switched off ML-DSA signatures (emergency soft fork) and the payment was " +
    "not sent. Your coins are safe: this wallet now signs with its recovery key (SLH-DSA), which is larger, so the fee " +
    "is higher. Check the new amounts and send again."

sealed interface Screen {
    data object Welcome : Screen
    data class ShowNewWords(val words: String) : Screen
    data class VerifyWords(val words: String, val positions: List<Int>) : Screen
    data object Restore : Screen
    data class SetPin(val keys: Keys) : Screen
    data object Unlock : Screen
    data object Home : Screen
    data object Receive : Screen
    data object Send : Screen
    data class Review(val tx: JSONObject, val to: String, val sendAll: Boolean, val notice: String? = null) : Screen
    data class Sent(val txid: String) : Screen
    data object Join : Screen
    data class JoinReview(val txs: List<JSONObject>, val coins: Int) : Screen
    data class Joined(val txids: List<String>) : Screen
    data object Settings : Screen
    data object RevealWords : Screen

    // Shared accounts (Models.kt, ModelsUi.kt)
    data object Accounts : Screen
    data class MyKeyCard(val card: String, val fingerprint: String, val index: Int) : Screen
    data class NewAccount(val type: ModelType) : Screen
    data object JoinAccount : Screen
    data class ContractCreated(val account: ModelAccount) : Screen
    data class ConfirmContract(val label: String, val contract: String, val info: JSONObject) : Screen
    data class Account(val id: String) : Screen
    data class AccountReceive(val id: String) : Screen
    data class AccountSend(val id: String, val mode: SpendMode) : Screen
    data class AccountReview(val id: String, val mode: SpendMode, val result: JSONObject) : Screen
    data class ShareRequest(val id: String, val result: JSONObject) : Screen
    data class SignRequest(val id: String) : Screen
}

class AppModel(val vault: Vault, val models: ModelStore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var screen by mutableStateOf<Screen>(if (vault.hasWallet) Screen.Unlock else Screen.Welcome)
    var keys: Keys? = null
        private set
    var state by mutableStateOf<WalletState?>(null)
    var fees by mutableStateOf<FeeRates?>(null)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var coinbaseMaturity = 100
        private set

    init {
        initCore()
    }

    private fun initCore() {
        try {
            coinbaseMaturity = Core.init(vault.network).getInt("coinbase_maturity")
        } catch (e: Exception) {
            error = e.message
        }
    }

    val api: Api get() = Api(vault.server)

    /** Runs `work` off the main thread with a busy indicator; errors go to `error`. */
    /** The running task: locking the wallet cancels it, so it can never open a confirm screen without the PIN. */
    private var running: kotlinx.coroutines.Job? = null
    private var taskGeneration = 0

    fun task(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        val generation = ++taskGeneration
        running = scope.launch {
            try {
                work()
            } catch (e: kotlinx.coroutines.CancellationException) {
                // the wallet was locked: nothing to show
            } catch (e: WrongPinException) {
                error = "Wrong PIN."
            } catch (e: LockedOutException) {
                error = "Too many wrong PINs. Try again in ${e.seconds} seconds."
            } catch (e: java.io.IOException) {
                error = "Cannot reach the server (${vault.server}): ${e.message}"
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                // A task cancelled by lock() must not clear the busy flag of a newer one.
                if (generation == taskGeneration) busy = false
            }
        }
    }

    // QR reader
    var launchScanner: (() -> Unit)? = null
    var scanning = false
        private set
    private var scanStartedAt = 0L
    /** The last QR read on the Send screen: (address, amount or null). */
    var scanned by mutableStateOf<Pair<String, String?>?>(null)

    fun scan() {
        val launch = launchScanner ?: return
        scanning = true
        scanStartedAt = System.currentTimeMillis()
        error = null
        launch()
    }

    fun scanFinished(contents: String?) {
        scanning = false
        if (contents == null) return
        val p = parsePaymentQr(contents)
        if (p == null) error = "This QR code is not a PQCH address." else scanned = p
    }

    fun checkScanTimeout() {
        if (scanning && System.currentTimeMillis() - scanStartedAt > 120_000) {
            scanning = false
            lock()
        }
    }

    fun go(s: Screen) {
        error = null
        screen = s
    }

    fun lock() {
        running?.cancel()
        running = null
        taskGeneration++
        busy = false
        keys = null
        state = null
        accountStates = emptyMap()
        requestPreview = null
        if (vault.hasWallet) go(Screen.Unlock)
    }

    fun createWallet() = task {
        val words = withContext(Dispatchers.Default) { Core.newMnemonic() }
        go(Screen.ShowNewWords(words))
    }

    fun startVerify(words: String) {
        val positions = (0 until 24).shuffled().take(3).sorted()
        go(Screen.VerifyWords(words, positions))
    }

    fun restore(words: String, passphrase: String) = task {
        val normalized = withContext(Dispatchers.Default) { Core.normalizeMnemonic(words) }
            ?: throw CoreException("These are not 24 valid recovery words. Check each word and its order.")
        go(Screen.SetPin(Keys(normalized, passphrase)))
    }

    fun savePin(k: Keys, pin: String) = task {
        withContext(Dispatchers.Default) {
            val id = Core.walletId(k)
            vault.store(k, pin, id)
        }
        keys = k
        go(Screen.Home)
        refreshNow()
    }

    fun unlock(pin: String) = task {
        val k = withContext(Dispatchers.Default) { vault.unlock(pin) }
        keys = k
        // The balance saved last time shows at once; the real one replaces it when it arrives.
        state = withContext(Dispatchers.Default) { vault.savedState?.let { StateCache.decode(it, k) } }
        go(Screen.Home)
        refreshNow()
    }

    fun refresh() = task { refreshNow() }

    private suspend fun refreshNow() {
        val k = keys ?: return
        val api = this.api
        val network = vault.network
        val maturity = coinbaseMaturity
        val result = withContext(Dispatchers.IO) { WalletSync(k, api, maturity).sync() to fetchFees(api) }
        // The network changed meanwhile: this balance belongs to the other one.
        if (vault.network != network || keys !== k) return
        state = result.first
        fees = result.second
        val saved = withContext(Dispatchers.Default) { StateCache.encode(result.first, k) }
        if (keys === k) vault.savedState = saved
    }

    fun review(to: String, amount: Long?, sendAll: Boolean, feeRate: Double) = task {
        val k = keys ?: return@task
        val s = state ?: throw CoreException("Refresh the balance first.")
        if (s.savedAt != null) throw CoreException("The balance is still updating. Wait a moment and try again.")
        val coins = s.coins.filter { !it.immature }
        if (coins.isEmpty()) throw CoreException("No coins to spend yet.")
        val request = JSONObject()
            .put("utxos", org.json.JSONArray(coins.map {
                JSONObject().put("txid", it.txid).put("vout", it.vout).put("value", it.value)
                    .put("branch", it.branch).put("index", it.index)
            }))
            .put("to", to.trim())
            .put("fee_rate", feeRate)
            .put("change_index", s.changeIndex)
            .put("send_all", sendAll)
            .put("locktime", s.tipHeight)
            .put("recovery", vault.mldsaDisabled)
        if (!sendAll) request.put("amount", amount ?: throw CoreException("Enter the amount."))
        val tx = withContext(Dispatchers.Default) { Core.createTx(k, request) }
        if (tx.getLong("vsize") > MAX_STANDARD_VSIZE) {
            throw CoreException("This payment needs too many coins (${tx.getJSONArray("inputs").length()}): the network would refuse it. Use \"Join coins\" on the main screen first, then pay.")
        }
        lastRequest = request
        go(Screen.Review(tx, to.trim(), sendAll))
    }

    /** The request behind the transaction on the Review screen (to sign it again another way). */
    private var lastRequest: JSONObject? = null

    /** Something that happened while the wallet was locked, shown on the main screen until dismissed. */
    var notice by mutableStateOf<String?>(null)

    /**
     * Sends a transaction even if the wallet is locked meanwhile (the request cannot be taken back once it left).
     * If it was locked, the outcome is kept in `notice` instead of being lost, so the person does not pay twice.
     */
    private suspend fun send(api: Api, hex: String): String =
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { api.broadcast(hex) }

    private suspend fun lockedMeanwhile(txids: List<String>): Boolean {
        if (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive != false) return false
        notice = "While the wallet was locked, ${txids.size} transaction(s) went out to the network: " +
            txids.joinToString(", ") + ". Check the history before sending again."
        return true
    }

    fun broadcast(tx: JSONObject) = task {
        val api = this.api
        val txid = try {
            send(api, tx.getString("hex"))
        } catch (e: ApiException) {
            // The ML-DSA emergency soft fork is active (the node says so): from now on this wallet signs
            // with its SLH-DSA recovery key. The same payment is signed again that way and shown for a
            // new confirmation, because its fee is higher. Nothing was sent.
            val request = lastRequest
            val screen = this.screen
            if (!(e.message ?: "").contains(MLDSA_DISABLED) || request == null || screen !is Screen.Review || tx.optBoolean("recovery")) throw e
            vault.mldsaDisabled = true
            val k = keys ?: throw e
            val again = JSONObject(request.toString()).put("recovery", true)
            val signed = withContext(Dispatchers.Default) { Core.createTx(k, again) }
            lastRequest = again
            go(Screen.Review(signed, screen.to, screen.sendAll, RECOVERY_NOTICE))
            return@task
        }
        if (lockedMeanwhile(listOf(txid))) return@task
        go(Screen.Sent(txid))
        try {
            refreshNow()
        } catch (e: Exception) {
            // the payment went out; the balance updates on the next refresh
        }
    }

    // ---------- joining coins (consolidation) ----------

    /** The coins a join can spend: confirmed and mature. */
    fun joinableCoins(): List<Coin> = state?.coins?.filter { it.confirmed && !it.immature } ?: emptyList()

    /**
     * Signs the transactions that join this wallet's coins: up to JOIN_BATCH coins each (fewer with the recovery
     * key, whose signatures are larger), every one to a new address of this wallet. Nothing is sent yet: the
     * JoinReview screen shows the coins, the amounts and the total fee first.
     */
    fun prepareJoin(feeRate: Double) = task {
        val k = keys ?: return@task
        val s = state ?: throw CoreException("Refresh the balance first.")
        if (s.savedAt != null) throw CoreException("The balance is still updating. Wait a moment and try again.")
        val recovery = vault.mldsaDisabled
        val per = if (recovery) JOIN_BATCH_RECOVERY else JOIN_BATCH
        val batches = joinBatches(joinableCoins(), per)
        if (batches.isEmpty()) throw CoreException("There is nothing to join: the wallet needs at least 2 spendable coins.")
        val txs = withContext(Dispatchers.Default) {
            // New change addresses of this wallet, one per transaction, after the next unused one.
            val to = Core.addresses(k, 1, s.changeIndex, batches.size)
            batches.mapIndexed { i, batch ->
                val request = JSONObject()
                    .put("utxos", org.json.JSONArray(batch.map {
                        JSONObject().put("txid", it.txid).put("vout", it.vout).put("value", it.value)
                            .put("branch", it.branch).put("index", it.index)
                    }))
                    .put("to", to[i])
                    .put("fee_rate", feeRate)
                    .put("change_index", s.changeIndex + i)
                    .put("send_all", true)
                    .put("locktime", s.tipHeight)
                    .put("recovery", recovery)
                Core.createTx(k, request).also {
                    if (it.getLong("vsize") > MAX_STANDARD_VSIZE) throw CoreException("A joining transaction came out too large (${it.getLong("vsize")} vB).")
                }
            }
        }
        go(Screen.JoinReview(txs, txs.sumOf { it.getJSONArray("inputs").length() }))
    }

    /** Sends the joining transactions one by one; if one is refused, says how many went out. */
    fun broadcastJoin(txs: List<JSONObject>) = task {
        val api = this.api
        val sent = ArrayList<String>()
        try {
            for (tx in txs) {
                sent += send(api, tx.getString("hex"))
                if (lockedMeanwhile(sent)) return@task // the rest are not sent; they can be prepared again
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (sent.isNotEmpty() && lockedMeanwhile(sent)) return@task
            val msg = e.message ?: e.toString()
            if (msg.contains(MLDSA_DISABLED)) vault.mldsaDisabled = true
            val why = when {
                msg.contains(MLDSA_DISABLED) -> RECOVERY_NOTICE.substringBefore(" Check") + " Prepare the join again."
                // The server may have taken the transaction before the connection failed.
                e is java.io.IOException -> "The connection failed ($msg): the last one may have gone out anyway. Refresh before trying again."
                else -> msg
            }
            throw CoreException(
                if (sent.isEmpty()) "Nothing was sent. $why"
                else "${sent.size} of ${txs.size} transactions were sent; the others were not. $why Refresh and join the remaining coins later."
            )
        }
        go(Screen.Joined(sent))
        try {
            refreshNow()
        } catch (e: Exception) {
            // the coins were joined; the balance updates on the next refresh
        }
    }

    /**
     * The address to show on the Receive screen when the server cannot be reached: the one from the saved
     * balance, else the wallet's first address. Either may have been used already (the Receive screen says so).
     */
    fun offlineReceiveAddress(): String? {
        state?.receiveAddress?.takeIf { it.isNotEmpty() }?.let { return it }
        val k = keys ?: return null
        return try {
            Core.addresses(k, 0, 0, 1).first()
        } catch (e: Exception) {
            null
        }
    }

    fun setServer(network: String, server: String) {
        if (busy) {
            error = "Wait for the current task to finish, then save again."
            return
        }
        vault.network = network
        if (server.isNotBlank()) vault.server = server
        initCore()
        state = null
        refresh()
    }

    fun checkPin(pin: String, then: () -> Unit) = task {
        withContext(Dispatchers.Default) { vault.unlock(pin) }
        then()
    }

    fun wipe() {
        notice = null
        vault.wipe()
        models.wipe()
        accountStates = emptyMap()
        keys = null
        state = null
        go(Screen.Welcome)
    }
    // ---------- shared accounts (vault, inheritance, family) ----------

    var share: (String) -> Unit = {}
    /** The share menu is open: like the QR reader, it is not leaving the app. */
    var sharing = false
    var accountStates by mutableStateOf<Map<String, ModelState>>(emptyMap())
    var requestPreview by mutableStateOf<JSONObject?>(null)

    fun accounts(): List<ModelAccount> = models.list(vault.network)
    fun account(id: String): ModelAccount? = accounts().firstOrNull { it.id == id }

    fun showMyCard() = task {
        val k = keys ?: return@task
        val index = models.nextCard(vault.network)
        val c = withContext(Dispatchers.Default) { ModelCore.keyCard(k, index) }
        // Reserved as soon as it is shown (it may be sent to someone): a later account made on this phone
        // takes the next card, so two accounts never share a card.
        models.cardUsed(vault.network, index)
        go(Screen.MyKeyCard(c.getString("card"), c.getString("fingerprint"), index))
    }

    fun createAccount(type: ModelType, label: String, others: List<String>, waitDays: Int?) = task {
        val k = keys ?: return@task
        val network = vault.network
        val account = withContext(Dispatchers.Default) {
            val index = models.nextCard(network)
            val mine = ModelCore.keyCard(k, index).getString("card")
            val created = ModelCore.create(type, listOf(mine) + others.map { it.trim() }, waitDays)
            val info = ModelCore.info(created.getString("contract"), k)
            models.cardUsed(network, index)
            saveAccount(label, created.getString("contract"), info)
        }
        go(Screen.ContractCreated(account))
    }

    /**
     * Checks a contract received from someone else and shows its terms (ConfirmContract) before saving it: what
     * this wallet can do, what the others can do, the waiting time and the fingerprint to compare by phone.
     */
    fun joinAccount(label: String, contract: String) = task {
        val k = keys ?: return@task
        val network = vault.network
        val info = withContext(Dispatchers.Default) { ModelCore.info(contract.trim(), k) }
        if (info.getJSONArray("mine").length() == 0) {
            throw CoreException("None of the key cards in this contract comes from this wallet. Send your key card from this phone (same network) to whoever makes the account, then add the contract they send back.")
        }
        if (ModelType.of(info.getString("type")) == ModelType.INHERITANCE) {
            val min = minInheritanceDays(network)
            if (info.optLong("wait_seconds") < (min - 1) * 86400L) {
                throw CoreException("This inheritance contract has a waiting time of ${daysText(info.optLong("wait_seconds"))}: the heir could take the coins almost at once. The app only accepts $min days or more. Ask for a new contract.")
            }
        }
        go(Screen.ConfirmContract(label, contract.trim(), info))
    }

    fun confirmJoin(s: Screen.ConfirmContract) = task {
        val account = withContext(Dispatchers.Default) { saveAccount(s.label, s.contract, s.info) }
        openAccount(account.id)
    }

    private fun saveAccount(label: String, contract: String, info: JSONObject): ModelAccount {
        val type = ModelType.of(info.getString("type"))
        val mine = info.getJSONArray("mine").let { m -> (0 until m.length()).map { m.getInt(it) } }
        val cards = info.getJSONArray("cards")
        for (p in mine) models.cardUsed(vault.network, cards.getJSONObject(p).getInt("index"))
        val account = ModelAccount(
            id = info.getString("id"), type = type, label = label.ifBlank { type.title }, contract = contract,
            fingerprint = info.getString("fingerprint"), mine = mine, waitSeconds = info.optLong("wait_seconds"),
        )
        models.save(vault.network, account)
        return account
    }

    fun removeAccount(id: String) {
        models.remove(vault.network, id)
        accountStates = accountStates - id
        go(Screen.Accounts)
    }

    fun openAccount(id: String) {
        go(Screen.Account(id))
        refreshAccount(id)
    }

    fun refreshAccount(id: String) = task { refreshAccountNow(id) }

    private suspend fun refreshAccountNow(id: String) {
        val a = account(id) ?: return
        val api = this.api
        val needFees = fees == null
        val (st, f) = withContext(Dispatchers.IO) { ModelSync(a, api).sync() to (if (needFees) fetchFees(api) else null) }
        accountStates = accountStates + (id to st)
        if (f != null) fees = f
    }

    fun accountSpend(a: ModelAccount, mode: SpendMode, to: String, amount: Long?, sendAll: Boolean, feeRate: Double, cosigner: Int) = task {
        val k = keys ?: return@task
        val st = accountStates[a.id] ?: throw CoreException("Refresh the account first.")
        val now = System.currentTimeMillis() / 1000
        val coins = when (mode) {
            // Only the coins whose waiting time is over: the network refuses the others.
            SpendMode.CLAIM -> st.coins.filter { it.confirmed && it.time != null && it.time + a.waitSeconds + CLAIM_MARGIN <= now }
            SpendMode.RESCUE, SpendMode.RENEW -> st.coins.filter { it.confirmed }
            else -> st.coins
        }
        if (coins.isEmpty()) throw CoreException("No coins to spend yet.")
        val destination = when (mode) {
            SpendMode.RENEW -> st.receiveAddress
            SpendMode.RESCUE, SpendMode.CLAIM -> state?.receiveAddress?.takeIf { it.isNotEmpty() }
                ?: throw CoreException("Refresh this wallet's own balance first (its address receives the coins).")
            else -> to
        }
        val signers = when (mode) {
            SpendMode.PAY, SpendMode.RENEW -> listOf(0)
            SpendMode.RESCUE, SpendMode.CLAIM -> listOf(1)
            SpendMode.PROPOSE -> listOf(a.me, cosigner)
        }
        val request = JSONObject()
            .put("contract", a.contract)
            .put("signers", org.json.JSONArray(signers))
            .put("utxos", org.json.JSONArray(coins.map {
                JSONObject().put("txid", it.txid).put("vout", it.vout).put("value", it.value).put("index", it.index)
            }))
            .put("to", destination)
            .put("fee_rate", feeRate)
            // Change goes one address after the one shown for receiving.
            .put("change_index", st.nextIndex + 1)
            .put("send_all", sendAll)
            .put("recovery", vault.mldsaDisabled)
        if (!sendAll) request.put("amount", amount ?: throw CoreException("Enter the amount."))
        val result = withContext(Dispatchers.Default) { ModelCore.spend(k, request) }
        if (result.optBoolean("complete")) go(Screen.AccountReview(a.id, mode, result)) else go(Screen.ShareRequest(a.id, result))
    }

    /** The change of a payment request may go at most this far past the account's first unused address. */
    private fun changeLimit(id: String): Int {
        val st = accountStates[id] ?: throw CoreException("Refresh the account first.")
        return st.nextIndex + REQUEST_CHANGE_MARGIN
    }

    fun previewRequest(id: String, text: String) = task {
        val k = keys ?: return@task
        val a = account(id) ?: return@task
        val maxChange = changeLimit(id)
        requestPreview = withContext(Dispatchers.Default) { ModelCore.requestInfo(a.contract, text.trim(), k, maxChange) }
    }

    fun signRequest(id: String, text: String) = task {
        val k = keys ?: return@task
        val a = account(id) ?: return@task
        val maxChange = changeLimit(id)
        val result = withContext(Dispatchers.Default) { ModelCore.requestSign(a.contract, text.trim(), k, maxChange) }
        requestPreview = null
        if (result.optBoolean("complete")) go(Screen.AccountReview(id, SpendMode.PROPOSE, result)) else go(Screen.ShareRequest(id, result))
    }

    fun broadcastAccount(id: String, hex: String) = task {
        val api = this.api
        val txid = try {
            send(api, hex)
        } catch (e: ApiException) {
            val msg = e.message ?: ""
            when {
                msg.contains("non-BIP68-final") -> throw CoreException("The network says the waiting time is not over yet for these coins. Try again later.")
                msg.contains(MLDSA_DISABLED) -> {
                    vault.mldsaDisabled = true
                    throw CoreException(RECOVERY_NOTICE.substringBefore(" Check") + " Prepare the payment again.")
                }
                else -> throw e
            }
        }
        if (lockedMeanwhile(listOf(txid))) return@task
        go(Screen.Sent(txid))
        try {
            refreshAccountNow(id)
            refreshNow()
        } catch (e: Exception) {
            // the payment went out; balances update on the next refresh
        }
    }
}
