// Copyright (c) 2026 The PQCH developers
// Distributed under the MIT software license, see the accompanying
// file COPYING or http://www.opensource.org/licenses/mit-license.php.

package org.pqch.wallet

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** What a payment from an account does. */
enum class SpendMode(val title: String) {
    PAY("Pay"),                    // vault daily key, inheritance owner
    RESCUE("Take everything out"), // vault emergency key → this wallet
    RENEW("Renew"),                // inheritance owner → a new address of the same account
    CLAIM("Claim the inheritance"),// heir → this wallet
    PROPOSE("Propose a payment"),  // family: needs a second member
}

private val dateFmt: DateFormat get() = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)

@Composable
fun CopyShare(m: AppModel, text: String, what: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(text) { mutableStateOf(false) }
    Primary("Share $what") { m.share(text) }
    Secondary(if (copied) "Copied ✓" else "Copy $what") { clipboard.setText(AnnotatedString(text)); copied = true }
}

@Composable
fun PasteField(label: String, value: String, onChange: (String) -> Unit) {
    val clipboard = LocalClipboardManager.current
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, maxLines = 3,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
    TextButton(onClick = { clipboard.getText()?.let { onChange(it.text.trim()) } }) { Text("Paste", color = Cyan) }
}

@Composable
fun Fingerprint(label: String, fp: String) {
    Panel {
        Text(label, color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Text(fp, color = Cyan, fontFamily = FontFamily.Monospace, fontSize = 22.sp, fontWeight = FontWeight.Bold)
    }
}

// ---------- list ----------

@Composable
fun AccountsScreen(m: AppModel) {
    val accounts = m.accounts()
    Page("Shared accounts", m, back = { m.go(Screen.Home) }) {
        Note("Accounts with more than one key, made only of rules the PQCH network has had since its first block. Each person keeps their own 24 words; only public key cards are exchanged.")
        if (accounts.isEmpty()) Note("No accounts yet.", Ink)
        for (a in accounts) {
            val st = m.accountStates[a.id]
            OutlinedButton(
                onClick = { m.openAccount(a.id) }, modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(a.label, color = Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("${a.type.title} · ${a.role}", color = Muted, fontSize = 13.sp)
                    Text(if (st == null) "—" else "${formatPqch(st.confirmed)} PQCH", color = Cyan, fontFamily = FontFamily.Monospace)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text("New account", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 8.dp))
        ModelPick(m, ModelType.VAULT, "Your phone pays; a second wallet you keep elsewhere can take the coins out if the phone is lost or stolen.")
        ModelPick(m, ModelType.INHERITANCE, "You spend as usual. If the coins stay untouched for the time you choose (up to 1 year), your heir can claim them.")
        ModelPick(m, ModelType.FAMILY, "Three people; any two must sign each payment.")
        Spacer(Modifier.height(8.dp))
        Text("Join an account", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 8.dp))
        Note("Someone is making an account with you: first send them your key card, then add the contract they send back.")
        Secondary("1. Send my key card") { m.showMyCard() }
        Secondary("2. Add a contract I received") { m.go(Screen.JoinAccount) }
    }
}

@Composable
fun ModelPick(m: AppModel, type: ModelType, text: String) {
    Panel {
        Text(type.title, color = Ink, fontWeight = FontWeight.Bold)
        Note(text)
        Secondary("Create") { m.go(Screen.NewAccount(type)) }
    }
}

// ---------- key card ----------

@Composable
fun MyKeyCardScreen(m: AppModel, s: Screen.MyKeyCard) {
    Page("My key card", m, back = { m.go(Screen.Accounts) }) {
        Note("Send this card to the person making the account (message, e-mail…). It holds only public keys: it cannot spend anything.")
        Fingerprint("CARD FINGERPRINT", s.fingerprint)
        Warning("When the account is made, check by phone or in person that you both see the same ACCOUNT fingerprint. That way nobody can swap a card on the way.")
        CopyShare(m, s.card, "key card")
        Note("Card number ${s.index} of this wallet. Each account uses a new card, so your accounts cannot be linked to each other.")
    }
}

// ---------- create / join ----------

@Composable
fun NewAccountScreen(m: AppModel, s: Screen.NewAccount) {
    var label by remember { mutableStateOf(s.type.title) }
    var card1 by remember { mutableStateOf("") }
    var card2 by remember { mutableStateOf("") }
    var wait by remember { mutableStateOf(180) }
    var understood by remember { mutableStateOf(false) }
    Page("New: ${s.type.title}", m, back = { m.go(Screen.Accounts) }) {
        OutlinedTextField(value = label, onValueChange = { label = it.take(40) }, label = { Text("Name (only on this phone)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp))
        when (s.type) {
            ModelType.VAULT -> {
                Note("This phone is the daily key. The emergency key is ANOTHER wallet that you keep somewhere else (a second phone, or PQCH Core on a computer). On it, open Shared accounts → Send my key card, and paste that card here.")
                PasteField("Key card of the emergency wallet", card1) { card1 = it }
                Warning("The emergency wallet can take the coins out at any time, so keep it as safe as this phone. If the phone is stolen, use the emergency wallet at once: whoever moves the coins first keeps them.")
            }
            ModelType.INHERITANCE -> {
                Note("You are the owner. Ask your heir to install PQCH Wallet, make their own wallet (with their own 24 words) and send you their key card.")
                PasteField("Key card of the heir", card1) { card1 = it }
                Text("The heir can claim a coin that has not moved for:", color = Ink, modifier = Modifier.padding(top = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                    // On the testnet a 1-day wait, to try the heir's side without waiting months.
                    (if (m.vault.network == "main") INHERITANCE_WAITS else listOf(1 to "1 day (test)") + INHERITANCE_WAITS).forEach { (days, name) ->
                        OutlinedButton(
                            onClick = { wait = days }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.outlinedButtonColors(containerColor = if (wait == days) Color(0x448B5CF6) else Color.Transparent),
                        ) { Text(name, color = if (wait == days) Ink else Muted, fontSize = 13.sp) }
                    }
                }
                Warning("Every coin you receive here starts its own clock. To keep the heir waiting, renew the account before the time runs out (the app shows the date). Renewing costs a normal fee.")
            }
            ModelType.FAMILY -> {
                Note("You are member 1. Ask the other two to send you their key cards (each from their own wallet).")
                PasteField("Key card of member 2", card1) { card1 = it }
                PasteField("Key card of member 3", card2) { card2 = it }
                Note("Any two of the three sign each payment: if one phone is lost, the other two still decide.")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            Checkbox(checked = understood, onCheckedChange = { understood = it })
            Text("I will keep a copy of the contract text: with the 24 words alone the account's coins cannot be found.", color = Ink, fontSize = 14.sp)
        }
        val ready = understood && card1.isNotBlank() && (s.type != ModelType.FAMILY || card2.isNotBlank())
        Primary("Create the account", enabled = ready) {
            val others = if (s.type == ModelType.FAMILY) listOf(card1, card2) else listOf(card1)
            m.createAccount(s.type, label.ifBlank { s.type.title }, others, if (s.type == ModelType.INHERITANCE) wait else null)
        }
    }
}

@Composable
fun ContractCreatedScreen(m: AppModel, s: Screen.ContractCreated) {
    val a = s.account
    Page("Account created", m, back = { m.go(Screen.Accounts) }) {
        Note("Now send this contract to the other " + if (a.type == ModelType.FAMILY) "two members." else if (a.type == ModelType.VAULT) "wallet (the emergency key)." else "person (the heir).")
        Fingerprint("ACCOUNT FINGERPRINT", a.fingerprint)
        Warning("Everybody must see this same fingerprint after adding the contract. Also keep a copy yourself (e-mail it to yourself or print it): it is needed to restore the account on a new phone.")
        Warning("Do not put coins in this account until the other " + (if (a.type == ModelType.FAMILY) "members have" else "wallet has") +
            " added the contract WITHOUT an error and confirmed the same fingerprint by phone. A key card changed on the way is only detected by the phone it came from.")
        CopyShare(m, a.contract, "contract")
        Primary("Open the account") { m.openAccount(a.id) }
    }
}

@Composable
fun JoinAccountScreen(m: AppModel) {
    var label by remember { mutableStateOf("") }
    var contract by remember { mutableStateOf("") }
    Page("Add a contract", m, back = { m.go(Screen.Accounts) }) {
        Note("Paste the contract text you received (it starts with pqchctr1:). It must contain the key card you sent from this wallet.")
        PasteField("Contract", contract) { contract = it }
        OutlinedTextField(value = label, onValueChange = { label = it.take(40) }, label = { Text("Name (only on this phone)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp))
        Primary("Add", enabled = contract.isNotBlank()) { m.joinAccount(label, contract) }
    }
}

@Composable
fun ConfirmContractScreen(m: AppModel, s: Screen.ConfirmContract) {
    val info = s.info
    val type = ModelType.of(info.getString("type"))
    val mine = info.getJSONArray("mine").let { j -> (0 until j.length()).map { j.getInt(it) } }
    val cards = info.getJSONArray("cards")
    val wait = daysText(info.optLong("wait_seconds"))
    Page("Check the contract", m, back = { m.go(Screen.JoinAccount) }) {
        Panel {
            ReviewLine("Model", type.title, Ink)
            when (type) {
                ModelType.VAULT -> {
                    Text(
                        if (0 in mine) "This wallet is the DAILY key: it pays from the account. The other key card is the EMERGENCY key: whoever holds it can take EVERYTHING out at any moment, without you."
                        else "This wallet is the EMERGENCY key: it can take everything out at any moment. The other key card is the daily key, which pays from the account.",
                        color = Ink, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp),
                    )
                }
                ModelType.INHERITANCE -> {
                    ReviewLine("Waiting time", wait, Ink)
                    Text(
                        if (0 in mine) "This wallet is the OWNER: it spends at any time. The heir can take any coin that has not moved for $wait."
                        else "This wallet is the HEIR: it can take a coin only after it has not moved for $wait. The owner spends at any time.",
                        color = Ink, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp),
                    )
                }
                ModelType.FAMILY -> Text(
                    "This wallet is member ${mine.first() + 1} of 3. Any two members together can spend everything; one alone cannot.",
                    color = Ink, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        Panel {
            Text("KEY CARDS", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            for (i in 0 until cards.length()) {
                val c = cards.getJSONObject(i)
                ReviewLine(if (i in mine) "${i + 1}. this wallet" else "${i + 1}. other", c.getString("fingerprint"), if (i in mine) Cyan else Ink)
            }
        }
        Fingerprint("ACCOUNT FINGERPRINT", info.getString("fingerprint"))
        Warning("Before adding it, call whoever sent the contract and compare this fingerprint and the key cards' fingerprints. If anything differs, do not add it and do not send coins to it.")
        Primary("The terms are right: add") { m.confirmJoin(s) }
        Secondary("Cancel") { m.go(Screen.Accounts) }
    }
}

// ---------- one account ----------

@Composable
fun AccountScreen(m: AppModel, s: Screen.Account) {
    val a = m.account(s.id) ?: run { m.go(Screen.Accounts); return }
    val st = m.accountStates[a.id]
    var askRemove by remember { mutableStateOf(false) }
    val now = System.currentTimeMillis() / 1000
    Page(a.label, m, back = { m.go(Screen.Accounts) }) {
        Text("${a.type.title} · ${a.role}", color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(10.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(HeroGradient).padding(20.dp)) {
            Text("BALANCE", color = Color(0xFFC4B5FD), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(if (st == null) "—" else formatPqch(st.confirmed), color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            Text("PQCH", color = Color(0xFF67E8F9), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            if (st != null && st.pending != 0L) Text("Pending: ${formatPqch(st.pending)} PQCH", color = Color(0xFFE9D5FF), fontSize = 13.sp)
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = { m.refreshAccount(a.id) }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("↻ Refresh", color = Muted) }

        if (st != null) when (a.type) {
            ModelType.VAULT -> if (a.me == 0) {
                Primary("Receive") { m.go(Screen.AccountReceive(a.id)) }
                Secondary("Pay") { m.go(Screen.AccountSend(a.id, SpendMode.PAY)) }
            } else {
                Note("This wallet is the emergency key. Use it if the daily phone is lost or stolen: everything goes to this wallet's own balance.")
                Primary("Take everything out", enabled = st.confirmed > 0) { m.go(Screen.AccountSend(a.id, SpendMode.RESCUE)) }
            }
            ModelType.INHERITANCE -> {
                val from = st.claimableFrom(a.waitSeconds)
                if (a.me == 0) {
                    if (from != null) {
                        val days = (from - now) / 86400
                        if (days < 30) Warning("Renew before ${dateFmt.format(Date(from * 1000))}: after that your heir can claim the coins.")
                        else Note("Renew before ${dateFmt.format(Date(from * 1000))} ($days days).", Ink)
                    }
                    Note("Waiting time: ${daysText(a.waitSeconds)} without movement.")
                    Primary("Receive") { m.go(Screen.AccountReceive(a.id)) }
                    Secondary("Pay") { m.go(Screen.AccountSend(a.id, SpendMode.PAY)) }
                    if (st.confirmed > 0) Secondary("Renew (restart the clock)") { m.go(Screen.AccountSend(a.id, SpendMode.RENEW)) }
                } else {
                    Note("You are the heir. You can claim coins that have not moved for ${daysText(a.waitSeconds)}.")
                    if (from != null) {
                        if (from + CLAIM_MARGIN <= now) Primary("Claim the inheritance") { m.go(Screen.AccountSend(a.id, SpendMode.CLAIM)) }
                        else Note("The first coin can be claimed from ${dateFmt.format(Date((from + CLAIM_MARGIN) * 1000))}.", Ink)
                    }
                }
            }
            ModelType.FAMILY -> {
                Primary("Receive") { m.go(Screen.AccountReceive(a.id)) }
                Secondary("Propose a payment") { m.go(Screen.AccountSend(a.id, SpendMode.PROPOSE)) }
                Secondary("Sign a payment request") { m.go(Screen.SignRequest(a.id)) }
            }
        }
        Spacer(Modifier.height(10.dp))
        Fingerprint("ACCOUNT FINGERPRINT", a.fingerprint)
        Secondary("Share the contract again") { m.share(a.contract) }
        OutlinedButton(onClick = { askRemove = true }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
            Text("Remove from this phone", color = Red)
        }
    }
    if (askRemove) {
        AlertDialog(
            onDismissRequest = { askRemove = false },
            title = { Text("Remove the account from this phone?") },
            text = { Text("The coins stay on the network. To see them again you need the contract text (and these 24 words).") },
            confirmButton = { TextButton(onClick = { askRemove = false; m.removeAccount(a.id) }) { Text("Remove", color = Red) } },
            dismissButton = { TextButton(onClick = { askRemove = false }) { Text("Cancel") } },
        )
    }
}

/** An extra hour after the waiting time: the network counts with the median time of the last blocks. */
const val CLAIM_MARGIN = 3600L

@Composable
fun AccountReceiveScreen(m: AppModel, s: Screen.AccountReceive) {
    val a = m.account(s.id) ?: return
    val address = m.accountStates[a.id]?.receiveAddress ?: ""
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    Page("Receive: ${a.label}", m, back = { m.go(Screen.Account(a.id)) }) {
        Note("An address of the shared account. Every member's app shows the same addresses.")
        if (address.isNotEmpty()) {
            val qr = remember(address) { qrBitmap(address) }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Image(qr, contentDescription = "QR code of the address", modifier = Modifier.size(260.dp).clip(RoundedCornerShape(16.dp)).background(Color.White).padding(10.dp))
            }
            Spacer(Modifier.height(16.dp))
            Panel { Text(address, color = Ink, fontFamily = FontFamily.Monospace, fontSize = 15.sp) }
            Primary(if (copied) "Copied ✓" else "Copy address") { clipboard.setText(AnnotatedString(address)); copied = true }
        }
    }
}

@Composable
fun AccountSendScreen(m: AppModel, s: Screen.AccountSend) {
    val a = m.account(s.id) ?: return
    val st = m.accountStates[a.id]
    var to by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var sendAll by remember { mutableStateOf(false) }
    var cosigner by remember { mutableStateOf((0..2).first { it != a.me }) }
    val fees = m.fees ?: FeeRates(2.0, 1.0, 1.0)
    val fixedTo = s.mode == SpendMode.RESCUE || s.mode == SpendMode.RENEW || s.mode == SpendMode.CLAIM
    val toError = remember(to) { if (to.isBlank()) null else Core.addressError(to.trim()) }
    val parsed = parsePqch(amount)
    LaunchedEffect(m.scanned) {
        m.scanned?.let { (address, amt) -> to = address; if (amt != null) { amount = amt; sendAll = false }; m.scanned = null }
    }
    Page(s.mode.title, m, back = { m.go(Screen.Account(a.id)) }) {
        if (st != null) Note("In the account: ${formatPqch(st.confirmed + st.pending)} PQCH")
        when (s.mode) {
            SpendMode.RESCUE -> Note("Everything in the vault goes to this wallet's own balance, in one payment.", Ink)
            SpendMode.RENEW -> Note("Everything moves to a new address of the same account. The heir's clock starts again for all of it.", Ink)
            SpendMode.CLAIM -> Note("The coins that have waited long enough go to this wallet's own balance.", Ink)
            else -> {
                OutlinedTextField(
                    value = to, onValueChange = { to = it }, label = { Text("Pay to (PQCH address)") }, isError = toError != null, singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth(),
                )
                if (toError != null) Text(toError, color = Red, fontSize = 13.sp)
                val clipboard = LocalClipboardManager.current
                Row {
                    TextButton(onClick = { clipboard.getText()?.let { to = it.text.trim() } }) { Text("Paste", color = Cyan) }
                    TextButton(onClick = { m.scan() }) { Text("Scan QR code", color = Cyan) }
                }
                OutlinedTextField(
                    value = if (sendAll) "whole balance" else amount, onValueChange = { amount = it }, enabled = !sendAll,
                    label = { Text("Amount (PQCH)") }, singleLine = true, isError = !sendAll && amount.isNotBlank() && parsed == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = sendAll, onCheckedChange = { sendAll = it; if (it) amount = "" })
                    Text("Send the whole balance of the account", color = Ink, fontSize = 14.sp)
                }
                if (s.mode == SpendMode.PROPOSE) {
                    Text("Who signs with you?", color = Ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                        (0..2).filter { it != a.me }.forEach { p ->
                            OutlinedButton(
                                onClick = { cosigner = p }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.outlinedButtonColors(containerColor = if (cosigner == p) Color(0x448B5CF6) else Color.Transparent),
                            ) { Text("Member ${p + 1}", color = if (cosigner == p) Ink else Muted) }
                        }
                    }
                }
            }
        }
        Note("Fee: ${"%.1f".format(fees.normal)} quanta/vB. Payments from shared accounts are larger (more signatures), so the fee is higher than from your own wallet.")
        val ready = when {
            fixedTo -> st != null && st.confirmed > 0
            else -> to.isNotBlank() && toError == null && (sendAll || parsed != null)
        }
        Primary(if (s.mode == SpendMode.PROPOSE) "Prepare and sign my part" else "Review", enabled = ready) {
            m.accountSpend(a, s.mode, to.trim(), if (sendAll) null else parsed, sendAll || fixedTo, fees.normal, cosigner)
        }
    }
}

@Composable
fun PaymentSummary(r: JSONObject) {
    Panel {
        val outs = r.getJSONArray("outputs")
        for (i in 0 until outs.length()) {
            val o = outs.getJSONObject(i)
            Text(if (o.getBoolean("change")) "CHANGE (back to the account)" else "TO", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(o.getString("address"), color = if (o.getBoolean("change")) Muted else Ink, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            ReviewLine("Value", "${formatPqch(o.getLong("value"))} PQCH", if (o.getBoolean("change")) Muted else Ink)
            Spacer(Modifier.height(8.dp))
        }
        ReviewLine("Fee", "${formatPqch(r.getLong("fee"))} PQCH", Muted)
        ReviewLine("Size", "${r.getLong("vsize")} vB", Muted)
        if (r.optBoolean("recovery")) ReviewLine("Signed with", "recovery keys (SLH-DSA)", Muted)
        val signers = r.getJSONArray("signers")
        val signed = r.getJSONArray("signed_by")
        val names = (0 until signers.length()).map { signers.getInt(it) }
        val done = (0 until signed.length()).map { signed.getInt(it) }
        if (names.size > 1) ReviewLine("Signatures", names.joinToString("  ") { "M${it + 1} " + if (it in done) "✓" else "…" }, Cyan)
    }
}

@Composable
fun AccountReviewScreen(m: AppModel, s: Screen.AccountReview) {
    Page("Confirm: ${s.mode.title.lowercase()}", m, back = { m.go(Screen.Account(s.id)) }) {
        PaymentSummary(s.result)
        Warning("Check the address character by character. A payment cannot be undone.")
        Primary("Send now") { m.broadcastAccount(s.id, s.result.getString("hex")) }
        Secondary("Cancel") { m.go(Screen.Account(s.id)) }
    }
}

@Composable
fun ShareRequestScreen(m: AppModel, s: Screen.ShareRequest) {
    Page("Payment request", m, back = { m.go(Screen.Account(s.id)) }) {
        Note("Your signature is in. Send this request to the member who signs with you: they open the account → Sign a payment request, check it and sign. Then the payment goes out.")
        PaymentSummary(s.result)
        CopyShare(m, s.result.getString("request"), "request")
        Note("The request contains no secret. Anyone who changes it on the way only makes the signatures invalid.")
    }
}

@Composable
fun SignRequestScreen(m: AppModel, s: Screen.SignRequest) {
    var text by remember { mutableStateOf("") }
    val info = m.requestPreview
    Page("Sign a payment request", m, back = { m.go(Screen.Account(s.id)) }) {
        PasteField("Payment request (pqchreq1:…)", text) { text = it; m.requestPreview = null }
        if (info == null) {
            Primary("Check the request", enabled = text.isNotBlank()) { m.previewRequest(s.id, text) }
        } else {
            PaymentSummary(info)
            if (info.optBoolean("can_sign")) {
                Warning("Sign only if you agree with this payment: check the address with the member who asked.")
                Primary("Sign") { m.signRequest(s.id, text) }
            } else {
                Note("There is nothing for this wallet to sign: it has signed already, or the request asks other members.", Ink)
            }
        }
    }
}
