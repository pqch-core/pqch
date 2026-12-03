#!/usr/bin/env python3
# Copyright (c) 2026 The PQCH developers
# Distributed under the MIT software license, see the accompanying
# file COPYING or http://www.opensource.org/licenses/mit-license.php.
"""PQCH: the wallet models of the light wallet core (contrib/pqch/MODELOS.md) against the node.

Vault, inheritance and family (2 of 3) accounts are P2MR trees made only of opcodes valid since the
genesis block; this test checks that the node accepts every spending path the core builds, with the
size it announced, and refuses the ones that must wait:
- key cards: deterministic, recognised by their words, no secret inside;
- vault: the daily key spends; the emergency key takes everything out;
- inheritance: the owner spends at any time; the heir only after the waiting time (BIP68, by time);
- family: one member proposes, another signs, the node accepts; a third cannot add a signature;
- the SLH-DSA twin leaves work too; mistakes and tampering are refused with a message.
"""

import base64
import ctypes
import json
import os

from test_framework.test_framework import BitcoinTestFramework, SkipTest
from test_framework.util import assert_equal, assert_greater_than

COIN = 100_000_000


class LightWallet:
    def __init__(self, path):
        self.lib = ctypes.CDLL(path)
        self.lib.pqchw_call.restype = ctypes.c_void_p
        self.lib.pqchw_call.argtypes = [ctypes.c_char_p, ctypes.c_char_p]
        self.lib.pqchw_free.argtypes = [ctypes.c_void_p]

    def raw(self, method, **params):
        ptr = self.lib.pqchw_call(method.encode(), json.dumps(params).encode())
        try:
            return json.loads(ctypes.string_at(ptr).decode())
        finally:
            self.lib.pqchw_free(ptr)

    def call(self, method, **params):
        reply = self.raw(method, **params)
        assert reply["ok"], reply
        return reply["result"]

    def error(self, method, **params):
        reply = self.raw(method, **params)
        assert not reply["ok"], reply
        return reply["error"]


class PQCHModelsTest(BitcoinTestFramework):
    def set_test_params(self):
        self.num_nodes = 1
        self.setup_clean_chain = True
        self.legacy_bitcoin_scripts = False
        self.extra_args = [["-txindex"]]
        self.wallet_names = []

    def skip_test_if_missing_module(self):
        self.skip_if_no_wallet()

    def run_test(self):
        path = os.path.join(self.config["environment"]["BUILDDIR"], "lib", "libpqchwallet.so")
        if not os.path.exists(path):
            raise SkipTest("libpqchwallet.so not built")
        lw = self.lw = LightWallet(path)
        node = self.nodes[0]
        lw.call("init", chain="regtest")
        node.createwallet("miner")
        self.miner = node.get_wallet_rpc("miner")
        self.generatetoaddress(node, 120, self.miner.getnewaddress())

        self.words = [lw.call("new_mnemonic")["mnemonic"] for _ in range(4)]
        self.test_key_cards()
        self.test_vault()
        self.test_inheritance()
        self.test_family()
        self.test_mistakes()

    # Helpers -----------------------------------------------------------------------------------

    def fund(self, address, amount):
        """Sends `amount` PQCH to `address` and confirms it; returns the coin as the app sees it."""
        txid = self.miner.sendtoaddress(address, amount)
        self.generatetoaddress(self.nodes[0], 1, self.miner.getnewaddress())
        tx = self.nodes[0].getrawtransaction(txid, True)
        vout = next(o["n"] for o in tx["vout"] if o["scriptPubKey"].get("address") == address)
        return {"txid": txid, "vout": vout, "value": int(amount * COIN)}

    def addresses(self, contract, count=5):
        return [a["address"] for a in self.lw.call("contract_addresses", contract=contract, **{"from": 0}, count=count)]

    def accept(self, tx):
        result = self.nodes[0].testmempoolaccept([tx["hex"]])[0]
        assert result["allowed"], result
        assert_equal(result["vsize"], tx["vsize"])
        return result

    def send(self, tx):
        self.accept(tx)
        self.nodes[0].sendrawtransaction(tx["hex"])
        self.generatetoaddress(self.nodes[0], 1, self.miner.getnewaddress())

    def card(self, words, index=0):
        return self.lw.call("key_card", mnemonic=words, index=index)

    # Tests -------------------------------------------------------------------------------------

    def test_key_cards(self):
        lw = self.lw
        self.log.info("Key cards: the same words and index give the same card; nothing secret inside")
        a0 = self.card(self.words[0])
        assert_equal(a0, self.card(self.words[0]))
        assert a0["card"].startswith("pqchkey1:")
        assert a0["card"] != self.card(self.words[0], 1)["card"]
        assert a0["card"] != self.card(self.words[1])["card"]
        assert_equal(len(a0["fingerprint"]), 19)
        # With a passphrase it is another wallet, so another card.
        assert a0["card"] != lw.call("key_card", mnemonic=self.words[0], passphrase="x", index=0)["card"]

    def test_vault(self):
        lw = self.lw
        phone, spare = self.words[0], self.words[1]
        self.log.info("Vault: the phone's card (daily) and the emergency card of another wallet")
        vault = lw.call("contract_create", type="vault", cards=[self.card(phone)["card"], self.card(spare)["card"]])["contract"]
        info = lw.call("contract_info", contract=vault, mnemonic=phone)
        assert_equal(info["type"], "vault")
        assert_equal(info["mine"], [0])
        assert_equal(lw.call("contract_info", contract=vault, mnemonic=spare)["mine"], [1])
        assert_equal(lw.call("contract_info", contract=vault, mnemonic=self.words[2])["mine"], [])
        self.log.info("Vault: a card whose SLH-DSA key was swapped on the way is refused by its owner")
        genuine = self.card(spare)["card"]
        raw = bytearray(base64.b64decode(genuine.split(":", 1)[1]))
        thief = bytearray(base64.b64decode(self.card(self.words[2])["card"].split(":", 1)[1]))
        assert_equal(raw[-33], 32)  # the SLH-DSA key is the last field: 32 bytes
        forged = "pqchkey1:" + base64.b64encode(bytes(raw[:-32] + thief[-32:])).decode()
        evil = lw.call("contract_create", type="vault", cards=[self.card(phone)["card"], forged])["contract"]
        assert "was altered" in lw.error("contract_info", contract=evil, mnemonic=spare)
        assert_equal(lw.call("contract_info", contract=evil, mnemonic=self.words[2])["mine"], [])

        addr = self.addresses(vault)
        assert addr[0].startswith("pqcrt1p") and len(set(addr)) == 5
        # Anyone with the contract computes the same addresses: the emergency wallet watches them.
        assert_equal(addr, self.addresses(vault))

        coins = [dict(self.fund(addr[0], 3), index=0), dict(self.fund(addr[1], 2), index=1)]
        self.log.info("Vault: the phone pays alone, change back to the vault")
        to = self.miner.getnewaddress()
        tx = lw.call("contract_spend", contract=vault, mnemonic=phone, signers=[0], utxos=coins, to=to, amount=COIN, fee_rate=1, change_index=2)
        assert tx["complete"] and "request" not in tx
        assert_equal(tx["amount"], COIN)
        assert_equal(sum(o["change"] for o in tx["outputs"]), 1)
        assert_equal([o["address"] for o in tx["outputs"] if o["change"]], [addr[2]])
        assert_equal(tx["fee"], int(self.accept(tx)["fees"]["base"] * COIN))
        assert_greater_than(tx["fee"], tx["vsize"] - 1)
        self.send(tx)

        self.log.info("Vault: the emergency wallet cannot sign as the phone, but takes everything out at once")
        change = next(o for o in tx["outputs"] if o["change"])
        decoded = self.nodes[0].decoderawtransaction(tx["hex"])
        vout = next(o["n"] for o in decoded["vout"] if o["scriptPubKey"]["address"] == addr[2])
        left = [c for c in coins if f'{c["txid"]}' not in [i["txid"] for i in decoded["vin"]]]
        left.append({"txid": tx["txid"], "vout": vout, "value": change["value"], "index": 2})
        assert "none of these signers" in lw.error("contract_spend", contract=vault, mnemonic=spare, signers=[0], utxos=left, to=to, fee_rate=1, change_index=3, send_all=True)
        rescue_to = self.miner.getnewaddress()
        tx = lw.call("contract_spend", contract=vault, mnemonic=spare, signers=[1], utxos=left, to=rescue_to, fee_rate=1, change_index=3, send_all=True)
        assert tx["complete"]
        assert_equal(tx["amount"] + tx["fee"], sum(c["value"] for c in left))
        self.send(tx)
        assert_equal(int(self.miner.getreceivedbyaddress(rescue_to) * COIN), tx["amount"])

    def test_inheritance(self):
        lw = self.lw
        node = self.nodes[0]
        owner, heir = self.words[0], self.words[2]
        self.log.info("Inheritance: the heir's card and a waiting time of 1 day")
        assert "waiting time" in lw.error("contract_create", type="inheritance", cards=[self.card(owner, 1)["card"], self.card(heir)["card"]])
        inh = lw.call("contract_create", type="inheritance", cards=[self.card(owner, 1)["card"], self.card(heir)["card"]], wait_days=1)["contract"]
        info = lw.call("contract_info", contract=inh)
        assert_equal(info["wait_seconds"], 169 * 512)  # 1 day, rounded up to 512-second units
        assert_equal(info["sequence"], (1 << 22) | 169)
        addr = self.addresses(inh)
        now = node.getblockheader(node.getbestblockhash())["time"]
        node.setmocktime(now + 10)
        coin = dict(self.fund(addr[0], 4), index=0)

        self.log.info("Inheritance: before the waiting time the node refuses the heir's payment")
        to = self.miner.getnewaddress()
        early = lw.call("contract_spend", contract=inh, mnemonic=heir, signers=[1], utxos=[coin], to=to, fee_rate=1, change_index=1, send_all=True)
        assert early["complete"]
        assert all(i["sequence"] == (1 << 22) | 169 for i in node.decoderawtransaction(early["hex"])["vin"])
        result = node.testmempoolaccept([early["hex"]])[0]
        assert not result["allowed"]
        assert_equal(result["reject-reason"], "non-BIP68-final")

        self.log.info("Inheritance: the owner spends at any time (renewing the coin restarts the wait)")
        renew = lw.call("contract_spend", contract=inh, mnemonic=owner, signers=[0], utxos=[coin], to=addr[1], fee_rate=1, change_index=2, send_all=True)
        self.accept(renew)

        self.log.info("Inheritance: after the waiting time (median time past) the heir's payment is accepted")
        for step in range(12):
            node.setmocktime(now + 169 * 512 + 600 + step)
            self.generatetoaddress(node, 1, self.miner.getnewaddress())
        self.send(early)
        assert_equal(int(self.miner.getreceivedbyaddress(to) * COIN), early["amount"])

        self.log.info("Inheritance through the SLH-DSA twin leaf: same wait, valid, bigger")
        coin = dict(self.fund(addr[2], 1), index=2)
        slh = lw.call("contract_spend", contract=inh, mnemonic=owner, signers=[0], recovery=True, utxos=[coin], to=to, fee_rate=1, change_index=3, send_all=True)
        assert slh["recovery"]
        assert_greater_than(slh["vsize"], 2000)
        self.send(slh)

    def test_family(self):
        lw = self.lw
        node = self.nodes[0]
        a, b, c = self.words[0], self.words[1], self.words[3]
        self.log.info("Family 2 of 3: three cards, one contract, everybody sees the same fingerprint")
        created = lw.call("contract_create", type="family", cards=[self.card(a, 2)["card"], self.card(b, 2)["card"], self.card(c)["card"]])
        fam = created["contract"]
        for words, pos in ((a, 0), (b, 1), (c, 2)):
            info = lw.call("contract_info", contract=fam, mnemonic=words)
            assert_equal(info["mine"], [pos])
            assert_equal(info["fingerprint"], created["fingerprint"])
        addr = self.addresses(fam)
        coins = [dict(self.fund(addr[0], 5), index=0), dict(self.fund(addr[3], 1), index=3)]

        self.log.info("Family: A proposes a payment with C; it is not complete with one signature")
        to = self.miner.getnewaddress()
        prop = lw.call("contract_spend", contract=fam, mnemonic=a, signers=[0, 2], utxos=coins, to=to, amount=3 * COIN, fee_rate=1, change_index=4)
        assert not prop["complete"] and "hex" not in prop
        assert prop["request"].startswith("pqchreq1:")
        assert_equal(prop["signers"], [0, 2])
        assert_equal(prop["signed_by"], [0])

        self.log.info("Family: C sees what is paid before signing")
        seen = lw.call("request_info", contract=fam, request=prop["request"], mnemonic=c, max_change_index=10)
        assert seen["can_sign"]
        assert_equal(seen["amount"], 3 * COIN)
        assert_equal(seen["fee"], prop["fee"])
        assert not lw.call("request_info", contract=fam, request=prop["request"], mnemonic=b, max_change_index=10)["can_sign"]
        assert "nothing to sign" in lw.error("request_sign", contract=fam, request=prop["request"], mnemonic=b, max_change_index=10)
        assert "nothing to sign" in lw.error("request_sign", contract=fam, request=prop["request"], mnemonic=a, max_change_index=10)
        assert_equal(seen["change_index"], 4)
        self.log.info("Family: change sent past the addresses a member's app watches is refused")
        assert "far beyond" in lw.error("request_info", contract=fam, request=prop["request"], mnemonic=c, max_change_index=3)
        assert "far beyond" in lw.error("request_sign", contract=fam, request=prop["request"], mnemonic=c, max_change_index=3)
        assert lw.call("request_info", contract=fam, request=prop["request"], mnemonic=c, max_change_index=4)["can_sign"]

        self.log.info("Family: C signs; the transaction is complete and the node accepts it")
        done = lw.call("request_sign", contract=fam, request=prop["request"], mnemonic=c, max_change_index=10)
        assert done["complete"]
        assert_equal(done["signed_by"], [0, 2])
        witness = node.decoderawtransaction(done["hex"])["vin"][0]["txinwitness"]
        assert_equal(len(witness), 6)  # 2 x (Schnorr + ML-DSA), script, control block
        self.send(done)
        assert_equal(self.miner.getreceivedbyaddress(to), 3)

        self.log.info("Family: a request changed on the way does not produce a valid transaction")
        coins = node.scantxoutset("start", [f"addr({x})" for x in addr])["unspents"]
        index_of = {x: i for i, x in enumerate(addr)}
        mine = []
        for u in coins:
            address = node.getrawtransaction(u["txid"], True)["vout"][u["vout"]]["scriptPubKey"]["address"]
            mine.append({"txid": u["txid"], "vout": u["vout"], "value": int(u["amount"] * COIN), "index": index_of[address]})
        prop = lw.call("contract_spend", contract=fam, mnemonic=b, signers=[1, 2], utxos=mine, to=to, fee_rate=1, change_index=5, send_all=True)
        other = lw.call("contract_create", type="family", cards=[self.card(a, 3)["card"], self.card(b, 3)["card"], self.card(c, 3)["card"]])["contract"]
        assert "another account" in lw.error("request_sign", contract=other, request=prop["request"], mnemonic=c, max_change_index=10)
        assert "damaged" in lw.error("request_sign", contract=fam, request=prop["request"][:-12], mnemonic=c, max_change_index=10)

        self.log.info("Family: B and C empty the account through the SLH-DSA twin leaf")
        prop = lw.call("contract_spend", contract=fam, mnemonic=b, signers=[2, 1], recovery=True, utxos=mine, to=to, fee_rate=1, change_index=5, send_all=True)
        done = lw.call("request_sign", contract=fam, request=prop["request"], mnemonic=c, max_change_index=10)
        assert done["complete"] and done["recovery"]
        self.send(done)
        assert_equal(node.scantxoutset("start", [f"addr({x})" for x in addr])["total_amount"], 0)

    def test_mistakes(self):
        lw = self.lw
        self.log.info("Mistakes are refused with a message")
        a, b = self.card(self.words[0], 5)["card"], self.card(self.words[1], 5)["card"]
        assert "takes 3 key cards" in lw.error("contract_create", type="family", cards=[a, b])
        assert "twice" in lw.error("contract_create", type="vault", cards=[a, a])
        assert "no waiting time" in lw.error("contract_create", type="family", cards=[a, b, self.card(self.words[2], 5)["card"]], wait_days=3)
        assert "type must be" in lw.error("contract_create", type="bank", cards=[a, b])
        assert "not a key card" in lw.error("contract_create", type="vault", cards=["hello", b])
        assert "damaged" in lw.error("contract_create", type="vault", cards=[a[:-20], b])
        vault = lw.call("contract_create", type="vault", cards=[a, b])["contract"]
        assert "not a contract" in lw.error("contract_addresses", contract=a, **{"from": 0}, count=1)
        # Pasted from a message with line breaks: still read.
        broken = vault[:40] + "\n" + vault[40:80] + " " + vault[80:]
        assert_equal(self.addresses(broken, 2), self.addresses(vault, 2))
        assert "cannot be spent by these signers" in lw.error("contract_spend", contract=vault, mnemonic=self.words[0], signers=[0, 1], utxos=[{"txid": "00" * 32, "vout": 0, "value": COIN, "index": 0}], to=self.miner.getnewaddress(), fee_rate=1, change_index=0, send_all=True)
        self.log.info("A contract made for the test networks is refused on the main network")
        lw.call("init", chain="main")
        assert "another network" in lw.error("contract_info", contract=vault)
        lw.call("init", chain="regtest")


if __name__ == '__main__':
    PQCHModelsTest(__file__).main()
