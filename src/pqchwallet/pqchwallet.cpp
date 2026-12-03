// Copyright (c) 2026 The PQCH developers
// Distributed under the MIT software license, see the accompanying
// file COPYING or http://www.opensource.org/licenses/mit-license.php.

#include <pqchwallet/pqchwallet.h>

#include <chainparams.h>
#include <coins.h>
#include <consensus/amount.h>
#include <core_io.h>
#include <key.h>
#include <key_io.h>
#include <policy/feerate.h>
#include <policy/policy.h>
#include <primitives/transaction.h>
#include <random.h>
#include <script/bip39.h>
#include <script/descriptor.h>
#include <script/interpreter.h>
#include <script/p2mr.h>
#include <script/p2mr_models.h>
#include <script/sign.h>
#include <script/signingprovider.h>
#include <script/solver.h>
#include <serialize.h>
#include <streams.h>
#include <support/cleanse.h>
#include <tinyformat.h>
#include <univalue.h>
#include <util/chaintype.h>
#include <util/rbf.h>
#include <util/strencodings.h>
#include <util/translation.h>

#include <algorithm>
#include <functional>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <stdexcept>
#include <string>
#include <vector>

const TranslateFn G_TRANSLATION_FUN{nullptr};

namespace {

struct Error : std::runtime_error {
    using std::runtime_error::runtime_error;
};

std::mutex g_mutex;
std::unique_ptr<ECC_Context> g_ecc;
std::optional<ChainType> g_chain;

//! Smallest fee rate the nodes relay (DEFAULT_MIN_RELAY_TX_FEE, in quanta per kvB → per vB).
constexpr double MIN_FEE_RATE{DEFAULT_MIN_RELAY_TX_FEE / 1000.0};
//! A fee rate above this is surely a mistake (a unit confusion).
constexpr double MAX_FEE_RATE{10'000};

const UniValue& Field(const UniValue& p, const std::string& key)
{
    const UniValue& v{p.find_value(key)};
    if (v.isNull()) throw Error(strprintf("missing parameter \"%s\"", key));
    return v;
}

std::string GetStr(const UniValue& p, const std::string& key)
{
    const UniValue& v{Field(p, key)};
    if (!v.isStr()) throw Error(strprintf("\"%s\" must be a string", key));
    return v.get_str();
}

std::string GetStrOr(const UniValue& p, const std::string& key, const std::string& fallback)
{
    return p.find_value(key).isNull() ? fallback : GetStr(p, key);
}

int64_t GetInt(const UniValue& p, const std::string& key, int64_t min, int64_t max)
{
    const UniValue& v{Field(p, key)};
    if (!v.isNum()) throw Error(strprintf("\"%s\" must be a number", key));
    const int64_t n{v.getInt<int64_t>()};
    if (n < min || n > max) throw Error(strprintf("\"%s\" must be between %d and %d", key, min, max));
    return n;
}

bool GetBoolOr(const UniValue& p, const std::string& key, bool fallback)
{
    const UniValue& v{p.find_value(key)};
    if (v.isNull()) return fallback;
    if (!v.isBool()) throw Error(strprintf("\"%s\" must be true or false", key));
    return v.get_bool();
}

void RequireInit()
{
    if (!g_chain) throw Error("call init first");
}

//! The words as typed on a phone (capitals, extra spaces): the BIP39 list is lowercase.
std::string Words(const UniValue& p)
{
    std::string words{GetStr(p, "mnemonic")};
    for (char& c : words) c = ToLower(c);
    return words;
}

p2mr::PQSeed SeedOf(const UniValue& p)
{
    std::string words{Words(p)};
    std::string passphrase{GetStrOr(p, "passphrase", "")};
    const auto seed{p2mr::SeedFromMnemonic(words, passphrase)};
    memory_cleanse(words.data(), words.size());
    memory_cleanse(passphrase.data(), passphrase.size());
    if (!seed) throw Error("the recovery words are not valid (24 words from the English BIP39 list)");
    return *seed;
}

/** The wallet's descriptor for one branch (0 receive, 1 change), as PQCH Core makes it (wallet/walletutil.cpp). */
std::unique_ptr<Descriptor> BranchDescriptor(const p2mr::PQSeed& seed, uint32_t branch, FlatSigningProvider& keys)
{
    std::string hex{HexStr(seed.bytes)};
    std::string desc{strprintf("p2mr(pqprv(%s)/360h/%sh/0h/%sh/*h)", hex, Params().IsTestChain() ? "1" : "0", branch)};
    std::string error;
    auto parsed{Parse(desc, keys, error, /*require_checksum=*/false)};
    memory_cleanse(hex.data(), hex.size());
    memory_cleanse(desc.data(), desc.size());
    if (parsed.size() != 1) throw Error("cannot build the wallet descriptor: " + error);
    return std::move(parsed[0]);
}

/** The output script of address `index` of a branch; its signing data goes into `provider`. */
CScript Derive(const Descriptor& desc, uint32_t index, FlatSigningProvider& provider)
{
    std::vector<CScript> scripts;
    FlatSigningProvider out;
    if (!desc.Expand(index, provider, scripts, out) || scripts.size() != 1) throw Error(strprintf("cannot derive address %d", index));
    provider.Merge(std::move(out));
    return scripts[0];
}

std::string AddressOf(const CScript& script)
{
    CTxDestination dest;
    if (!ExtractDestination(script, dest)) throw Error("cannot encode the address");
    return EncodeDestination(dest);
}

CScript ScriptOfAddress(const std::string& address)
{
    std::string error;
    const CTxDestination dest{DecodeDestination(address, error)};
    if (!IsValidDestination(dest)) throw Error(error.empty() ? "invalid address" : "invalid address: " + error);
    const CScript script{GetScriptForDestination(dest)};
    // Only P2MR outputs exist on PQCH (witness v1); anything else would be refused by the nodes.
    int version;
    std::vector<unsigned char> program;
    if (!script.IsWitnessProgram(version, program) || version != 1 || program.size() != 32) {
        throw Error("not a PQCH (P2MR) address");
    }
    return script;
}

CAmount Dust(const CScript& script)
{
    return GetDustThreshold(CTxOut(0, script), CFeeRate(DUST_RELAY_TX_FEE));
}

/** Virtual size of a transaction spending `inputs` P2MR outputs, each with a witness of `witness_size` bytes, to `outputs`. */
int64_t EstimateVSizeWitness(size_t inputs, const std::vector<CTxOut>& outputs, int64_t witness_size)
{
    CMutableTransaction tx;
    tx.vin.resize(inputs);
    tx.vout = outputs;
    const int64_t base{static_cast<int64_t>(GetSerializeSize(TX_NO_WITNESS(tx)))};
    const int64_t weight{base * WITNESS_SCALE_FACTOR + 2 /* marker and flag */ + static_cast<int64_t>(inputs) * witness_size};
    return (weight + WITNESS_SCALE_FACTOR - 1) / WITNESS_SCALE_FACTOR;
}

/** Virtual size of a transaction spending `inputs` standard P2MR outputs (hybrid leaf) to `outputs`. */
/** `recovery`: inputs signed through the SLH-DSA recovery leaf (after the ML-DSA emergency soft fork). */
int64_t EstimateVSize(size_t inputs, const std::vector<CTxOut>& outputs, bool recovery)
{
    return EstimateVSizeWitness(inputs, outputs, recovery ? p2mr::RecoveryWitnessSize(false) : p2mr::HybridWitnessSize(false));
}

CAmount FeeFor(double rate, int64_t vsize)
{
    return static_cast<CAmount>(std::ceil(rate * vsize));
}

UniValue Init(const UniValue& p)
{
    const std::string chain{GetStr(p, "chain")};
    ChainType type;
    if (chain == "main") type = ChainType::MAIN;
    else if (chain == "test") type = ChainType::TESTNET;
    else if (chain == "regtest") type = ChainType::REGTEST;
    else throw Error("chain must be \"main\", \"test\" or \"regtest\"");
    if (!g_ecc) g_ecc = std::make_unique<ECC_Context>();
    SelectParams(type);
    g_chain = type;
    UniValue r(UniValue::VOBJ);
    r.pushKV("chain", chain);
    r.pushKV("coinbase_maturity", Params().GetConsensus().nCoinbaseMaturity);
    r.pushKV("block_seconds", Params().GetConsensus().nPowTargetSpacing);
    return r;
}

UniValue NewMnemonic(const UniValue&)
{
    std::array<unsigned char, bip39::ENTROPY_SIZE> entropy;
    GetStrongRandBytes(entropy);
    std::string words{bip39::MnemonicFromEntropy(entropy)};
    memory_cleanse(entropy.data(), entropy.size());
    UniValue r(UniValue::VOBJ);
    r.pushKV("mnemonic", words);
    memory_cleanse(words.data(), words.size());
    return r;
}

UniValue CheckMnemonic(const UniValue& p)
{
    std::string words{Words(p)};
    const auto normalized{bip39::NormalizeMnemonic(words)};
    const bool valid{normalized && bip39::EntropyFromMnemonic(*normalized)};
    memory_cleanse(words.data(), words.size());
    UniValue r(UniValue::VOBJ);
    r.pushKV("valid", valid);
    if (valid) r.pushKV("normalized", *normalized);
    return r;
}

UniValue WalletId(const UniValue& p)
{
    UniValue r(UniValue::VOBJ);
    r.pushKV("id", SeedOf(p).Id().GetHex());
    return r;
}

UniValue Addresses(const UniValue& p)
{
    RequireInit();
    const p2mr::PQSeed seed{SeedOf(p)};
    const auto branch{static_cast<uint32_t>(GetInt(p, "branch", 0, 1))};
    const auto from{static_cast<uint32_t>(GetInt(p, "from", 0, p2mr::HARDENED - 1))};
    const auto count{static_cast<uint32_t>(GetInt(p, "count", 1, 1000))};
    if (uint64_t{from} + count > p2mr::HARDENED) throw Error("index out of range");
    FlatSigningProvider keys;
    const auto desc{BranchDescriptor(seed, branch, keys)};
    UniValue list(UniValue::VARR);
    for (uint32_t i{from}; i < from + count; ++i) {
        const CScript script{Derive(*desc, i, keys)};
        UniValue a(UniValue::VOBJ);
        a.pushKV("index", static_cast<int64_t>(i));
        a.pushKV("address", AddressOf(script));
        a.pushKV("script", HexStr(script));
        list.push_back(std::move(a));
    }
    return list;
}

UniValue CheckAddress(const UniValue& p)
{
    RequireInit();
    UniValue r(UniValue::VOBJ);
    try {
        const CScript script{ScriptOfAddress(GetStr(p, "address"))};
        r.pushKV("valid", true);
        r.pushKV("script", HexStr(script));
    } catch (const Error& e) {
        r.pushKV("valid", false);
        r.pushKV("error", e.what());
    }
    return r;
}

struct Utxo {
    COutPoint outpoint;
    CAmount value;
    uint32_t branch;
    uint32_t index;
    CScript script;
};

struct Plan {
    size_t used{0};
    CAmount pay{0}, change{0}, fee{0};
};

/**
 * Coin selection: the first k coins (largest first, `utxos` sorted) that pay amount and fee; all of
 * them with send_all. `vsize(k, outputs)` is the size of a transaction spending the first k coins.
 */
Plan Choose(const std::vector<Utxo>& utxos, const CScript& to, const CScript& change_script, CAmount amount, bool send_all,
            bool subtract_fee, double fee_rate, const std::function<int64_t(size_t, const std::vector<CTxOut>&)>& vsize)
{
    const CAmount dust_to{Dust(to)};
    const CAmount dust_change{Dust(change_script)};
    // Selection: the first k coins (largest first) that pay amount and fee.
    size_t used{0};
    CAmount pay{0}, change{0}, fee{0};
    CAmount total{0};
    for (size_t k{1}; k <= utxos.size() && used == 0; ++k) {
        total += utxos[k - 1].value;
        if (send_all && k < utxos.size()) continue; // send_all spends every coin
        const CAmount fee_with_change{FeeFor(fee_rate, vsize(k, {CTxOut(0, to), CTxOut(0, change_script)}))};
        const CAmount fee_without{FeeFor(fee_rate, vsize(k, {CTxOut(0, to)}))};
        if (subtract_fee) {
            const CAmount target{send_all ? total : amount};
            if (total < target) continue;
            const CAmount rest{total - target};
            if (!send_all && rest - 0 >= dust_change && target - fee_with_change >= dust_to) {
                pay = target - fee_with_change;
                change = rest;
                fee = fee_with_change;
            } else {
                pay = target - fee_without;
                change = 0;
                fee = total - pay; // what is left below dust goes to the fee
            }
            if (pay < dust_to) throw Error("the amount does not cover the fee");
            used = k;
        } else {
            if (total >= amount + fee_with_change && total - amount - fee_with_change >= dust_change) {
                pay = amount;
                change = total - amount - fee_with_change;
                fee = fee_with_change;
                used = k;
            } else if (total >= amount + fee_without) {
                pay = amount;
                change = 0;
                fee = total - amount; // a change below dust goes to the fee
                used = k;
            }
        }
    }
    if (used == 0) {
        CAmount available{0};
        for (const Utxo& u : utxos) available += u.value;
        throw Error(strprintf("insufficient funds: %s quanta available, not enough for the amount and its fee", available));
    }
    if (!send_all && !subtract_fee && pay < dust_to) throw Error("amount too small (dust)");
    return {used, pay, change, fee};
}

UniValue CreateTx(const UniValue& p)
{
    RequireInit();
    const p2mr::PQSeed seed{SeedOf(p)};
    FlatSigningProvider provider;
    const std::unique_ptr<Descriptor> branches[2]{BranchDescriptor(seed, 0, provider), BranchDescriptor(seed, 1, provider)};

    // Coins
    const UniValue list{Field(p, "utxos")};
    if (!list.isArray() || list.empty()) throw Error("\"utxos\" must be a non-empty list");
    std::vector<Utxo> utxos;
    for (const UniValue& u : list.getValues()) {
        if (!u.isObject()) throw Error("each utxo is an object");
        const auto txid{Txid::FromHex(GetStr(u, "txid"))};
        if (!txid) throw Error("utxo txid is not 64 hex digits");
        Utxo c;
        c.outpoint = COutPoint(*txid, static_cast<uint32_t>(GetInt(u, "vout", 0, 1'000'000)));
        c.value = GetInt(u, "value", 1, MAX_MONEY);
        c.branch = static_cast<uint32_t>(GetInt(u, "branch", 0, 1));
        c.index = static_cast<uint32_t>(GetInt(u, "index", 0, p2mr::HARDENED - 1));
        c.script = Derive(*branches[c.branch], c.index, provider);
        for (const Utxo& other : utxos) {
            if (other.outpoint == c.outpoint) throw Error("the same utxo is listed twice");
        }
        utxos.push_back(std::move(c));
    }
    // Largest first: fewest inputs, so the smallest transaction (each P2MR input is ~1 kvB).
    std::stable_sort(utxos.begin(), utxos.end(), [](const Utxo& a, const Utxo& b) { return a.value > b.value; });

    // Payment
    const CScript to{ScriptOfAddress(GetStr(p, "to"))};
    const bool send_all{GetBoolOr(p, "send_all", false)};
    const bool subtract_fee{send_all || GetBoolOr(p, "subtract_fee", false)};
    const CAmount amount{send_all ? 0 : GetInt(p, "amount", 1, MAX_MONEY)};
    const UniValue rate_v{Field(p, "fee_rate")};
    if (!rate_v.isNum()) throw Error("\"fee_rate\" must be a number (quanta per vB)");
    const double fee_rate{std::max(MIN_FEE_RATE, rate_v.get_real())};
    if (!(fee_rate <= MAX_FEE_RATE)) throw Error(strprintf("fee rate above %d quanta/vB: surely a mistake", MAX_FEE_RATE));
    const auto change_index{static_cast<uint32_t>(GetInt(p, "change_index", 0, p2mr::HARDENED - 1))};
    const CScript change_script{Derive(*branches[1], change_index, provider)};
    // PQCH: after the ML-DSA emergency soft fork (SEGURANCA.md) the coins can only be spent through the
    // SLH-DSA recovery leaf: larger inputs (~7.9 kB of witness), so a higher fee for the same rate.
    const bool recovery{GetBoolOr(p, "recovery", false)};

    const Plan plan{Choose(utxos, to, change_script, amount, send_all, subtract_fee, fee_rate, [&](size_t k, const std::vector<CTxOut>& outs) {
        return EstimateVSize(k, outs, recovery);
    })};
    const size_t used{plan.used};
    const CAmount pay{plan.pay}, change{plan.change}, fee{plan.fee};

    // Transaction (version 2, RBF so the fee can be raised later).
    CMutableTransaction mtx;
    mtx.version = 2;
    mtx.nLockTime = static_cast<uint32_t>(p.find_value("locktime").isNull() ? 0 : GetInt(p, "locktime", 0, 499'999'999));
    std::map<COutPoint, Coin> coins;
    UniValue inputs(UniValue::VARR);
    for (size_t i{0}; i < used; ++i) {
        mtx.vin.emplace_back(utxos[i].outpoint, CScript(), MAX_BIP125_RBF_SEQUENCE);
        coins.emplace(utxos[i].outpoint, Coin(CTxOut(utxos[i].value, utxos[i].script), 1, false));
        inputs.push_back(utxos[i].outpoint.hash.GetHex() + ":" + util::ToString(utxos[i].outpoint.n));
    }
    mtx.vout.emplace_back(pay, to);
    if (change > 0) {
        mtx.vout.emplace_back(change, change_script);
        // The change is not always the last output.
        if (FastRandomContext().randbool()) std::swap(mtx.vout[0], mtx.vout[1]);
    }
    std::map<int, bilingual_str> errors;
    SignOptions sign_options;
    sign_options.p2mr_recovery = recovery;
    if (!SignTransaction(mtx, &provider, coins, sign_options, errors) || !errors.empty()) {
        throw Error("signing failed: " + (errors.empty() ? std::string{"unknown"} : errors.begin()->second.original));
    }
    const CTransaction tx{mtx};
    const int64_t vsize{GetVirtualTransactionSize(tx)};
    if (FeeFor(MIN_FEE_RATE, vsize) > fee) throw Error("internal error: fee below the minimum relay fee");

    UniValue r(UniValue::VOBJ);
    r.pushKV("hex", EncodeHexTx(tx));
    r.pushKV("txid", tx.GetHash().GetHex());
    r.pushKV("fee", fee);
    r.pushKV("vsize", vsize);
    r.pushKV("amount", pay);
    r.pushKV("recovery", recovery);
    r.pushKV("inputs", std::move(inputs));
    if (change > 0) {
        UniValue c(UniValue::VOBJ);
        c.pushKV("address", AddressOf(change_script));
        c.pushKV("value", change);
        c.pushKV("index", static_cast<int64_t>(change_index));
        r.pushKV("change", std::move(c));
    } else {
        r.pushKV("change", UniValue{});
    }
    return r;
}

// ---------------------------------------------------------------------------------------------
// PQCH: ready-made models (script/p2mr_models.h, contrib/pqch/MODELOS.md): vault, inheritance and
// family (2 of 3). Key cards, contracts and payment requests travel as text: a prefix, then base64.

namespace models = p2mr::models;

constexpr std::string_view CARD_PREFIX{"pqchkey1:"};
constexpr std::string_view CONTRACT_PREFIX{"pqchctr1:"};
constexpr std::string_view REQUEST_PREFIX{"pqchreq1:"};
constexpr uint32_t NO_CHANGE{0xFFFFFFFF};

/** A payment from a family account that still needs a signature (a minimal PSBT for the models). */
struct Request {
    uint8_t version{1};
    uint256 contract_id;
    uint8_t leaf{0};
    uint32_t change_index{NO_CHANGE};
    std::vector<unsigned char> tx;    //!< unsigned transaction, without witness
    std::vector<CTxOut> spent;        //!< the coins spent, in input order
    std::vector<uint32_t> indices;    //!< contract address index of each input
    //! signatures by signer position: per input, {Schnorr, ML-DSA} or {SLH-DSA}
    std::vector<std::pair<uint8_t, std::vector<std::vector<std::vector<unsigned char>>>>> sigs;

    SERIALIZE_METHODS(Request, obj) { READWRITE(obj.version, obj.contract_id, obj.leaf, obj.change_index, obj.tx, obj.spent, obj.indices, obj.sigs); }
};

template <typename T>
std::string EncodeText(std::string_view prefix, const T& obj)
{
    DataStream s;
    s << obj;
    return std::string{prefix} + EncodeBase64(MakeUCharSpan(s));
}

template <typename T>
T DecodeText(std::string_view prefix, std::string text, const std::string& what)
{
    // Pasted from a message: spaces and line breaks may have been added.
    std::erase_if(text, [](char c) { return c == ' ' || c == '\n' || c == '\r' || c == '\t'; });
    if (text.rfind(prefix, 0) != 0) throw Error(strprintf("this is not a %s (it should start with %s)", what, prefix));
    const auto bytes{DecodeBase64(std::string_view{text}.substr(prefix.size()))};
    if (!bytes) throw Error(strprintf("the %s is damaged (not base64)", what));
    DataStream s{*bytes};
    T obj;
    try {
        s >> obj;
    } catch (const std::exception&) {
        throw Error(strprintf("the %s is damaged or incomplete", what));
    }
    if (!s.empty()) throw Error(strprintf("the %s is damaged (extra data)", what));
    return obj;
}

std::string Fingerprint(const uint256& id)
{
    const std::string hex{ToUpper(HexStr(std::span{id.begin(), 8}))};
    return hex.substr(0, 4) + "-" + hex.substr(4, 4) + "-" + hex.substr(8, 4) + "-" + hex.substr(12, 4);
}

uint8_t ChainByte() { return Params().IsTestChain() ? 1 : 0; }

const char* TypeName(models::Type t)
{
    switch (t) {
    case models::Type::VAULT: return "vault";
    case models::Type::INHERITANCE: return "inheritance";
    case models::Type::FAMILY: return "family";
    }
    return "?";
}

models::Contract ContractOf(const UniValue& p)
{
    auto c{DecodeText<models::Contract>(CONTRACT_PREFIX, GetStr(p, "contract"), "contract")};
    const std::string problem{c.Check()};
    if (!problem.empty()) throw Error("invalid contract: " + problem);
    if (c.chain != ChainByte()) throw Error("this contract is for another network");
    return c;
}

UniValue CardJson(const models::KeyCard& card)
{
    UniValue r(UniValue::VOBJ);
    r.pushKV("card", EncodeText(CARD_PREFIX, card));
    r.pushKV("id", card.Id().GetHex());
    r.pushKV("fingerprint", Fingerprint(card.Id()));
    r.pushKV("index", static_cast<int64_t>(card.index));
    return r;
}

UniValue KeyCardMethod(const UniValue& p)
{
    RequireInit();
    const p2mr::PQSeed seed{SeedOf(p)};
    const auto index{static_cast<uint32_t>(GetInt(p, "index", 0, p2mr::HARDENED - 1))};
    models::KeyCard card;
    if (!models::MakeKeyCard(seed, Params().IsTestChain(), index, card)) throw Error("cannot derive the key card");
    return CardJson(card);
}

UniValue ContractCreate(const UniValue& p)
{
    RequireInit();
    const std::string type{GetStr(p, "type")};
    models::Contract c;
    if (type == "vault") c.type = models::Type::VAULT;
    else if (type == "inheritance") c.type = models::Type::INHERITANCE;
    else if (type == "family") c.type = models::Type::FAMILY;
    else throw Error("type must be \"vault\", \"inheritance\" or \"family\"");
    c.chain = ChainByte();
    const UniValue& cards{Field(p, "cards")};
    if (!cards.isArray()) throw Error("\"cards\" must be a list of key cards");
    for (const UniValue& v : cards.getValues()) {
        if (!v.isStr()) throw Error("each key card is a string");
        c.cards.push_back(DecodeText<models::KeyCard>(CARD_PREFIX, v.get_str(), "key card"));
    }
    if (!p.find_value("wait_days").isNull()) {
        c.wait_units = models::WaitUnitsForDays(GetInt(p, "wait_days", 0, models::MAX_WAIT_DAYS));
    }
    GetStrongRandBytes(c.salt_seed);
    const std::string problem{c.Check()};
    if (!problem.empty()) throw Error(problem);
    UniValue r(UniValue::VOBJ);
    r.pushKV("contract", EncodeText(CONTRACT_PREFIX, c));
    r.pushKV("id", c.Id().GetHex());
    r.pushKV("fingerprint", Fingerprint(c.Id()));
    return r;
}

/** Positions of the contract's key cards that come from these words. */
std::vector<size_t> MyPositions(const models::Contract& c, const p2mr::PQSeed& seed)
{
    std::vector<size_t> mine;
    for (size_t i{0}; i < c.cards.size(); ++i) {
        const models::KeyCard& card{c.cards[i]};
        models::KeyCard own;
        if (!models::MakeKeyCard(seed, card.chain == 1, card.index, own)) continue;
        const bool hybrid{own.schnorr == card.schnorr || own.mldsa == card.mldsa};
        const bool whole{own.schnorr == card.schnorr && own.mldsa == card.mldsa && own.slhdsa == card.slhdsa};
        // Part of the card is ours and part is not: someone changed it on the way (for example its
        // SLH-DSA key, to take the coins through the SLH-DSA leaves). Never use such a contract.
        if (hybrid && !whole) throw Error("a key card in this contract was altered: it has some of this wallet's keys but not all of them. Do not use this contract or send coins to it");
        if (whole) mine.push_back(i);
    }
    return mine;
}

UniValue ContractInfo(const UniValue& p)
{
    RequireInit();
    const models::Contract c{ContractOf(p)};
    std::vector<size_t> mine;
    if (!p.find_value("mnemonic").isNull()) mine = MyPositions(c, SeedOf(p));
    UniValue r(UniValue::VOBJ);
    r.pushKV("type", TypeName(c.type));
    r.pushKV("id", c.Id().GetHex());
    r.pushKV("fingerprint", Fingerprint(c.Id()));
    r.pushKV("wait_seconds", c.WaitSeconds());
    r.pushKV("sequence", static_cast<int64_t>(c.Sequence()));
    UniValue cards(UniValue::VARR);
    for (size_t i{0}; i < c.cards.size(); ++i) {
        UniValue k(UniValue::VOBJ);
        k.pushKV("position", static_cast<int64_t>(i));
        k.pushKV("id", c.cards[i].Id().GetHex());
        k.pushKV("fingerprint", Fingerprint(c.cards[i].Id()));
        k.pushKV("index", static_cast<int64_t>(c.cards[i].index));
        k.pushKV("mine", std::find(mine.begin(), mine.end(), i) != mine.end());
        cards.push_back(std::move(k));
    }
    r.pushKV("cards", std::move(cards));
    UniValue m(UniValue::VARR);
    for (size_t i : mine) m.push_back(static_cast<int64_t>(i));
    r.pushKV("mine", std::move(m));
    return r;
}

UniValue ContractAddresses(const UniValue& p)
{
    RequireInit();
    const models::Contract c{ContractOf(p)};
    const auto from{static_cast<uint32_t>(GetInt(p, "from", 0, p2mr::HARDENED - 1))};
    const auto count{static_cast<uint32_t>(GetInt(p, "count", 1, 1000))};
    if (uint64_t{from} + count > p2mr::HARDENED) throw Error("index out of range");
    UniValue list(UniValue::VARR);
    for (uint32_t i{from}; i < from + count; ++i) {
        const CScript script{models::BuildTree(c, i).ScriptPubKey()};
        UniValue a(UniValue::VOBJ);
        a.pushKV("index", static_cast<int64_t>(i));
        a.pushKV("address", AddressOf(script));
        a.pushKV("script", HexStr(script));
        list.push_back(std::move(a));
    }
    return list;
}

CMutableTransaction TxOf(const Request& req)
{
    CMutableTransaction mtx;
    try {
        SpanReader{req.tx} >> TX_NO_WITNESS(mtx);
    } catch (const std::exception&) {
        throw Error("the payment request is damaged (transaction)");
    }
    return mtx;
}

/** The trees of the request's inputs; checks that every input is an address of the contract. */
std::vector<models::Tree> TreesOf(const models::Contract& c, const Request& req, const CMutableTransaction& mtx)
{
    if (req.contract_id != c.Id()) throw Error("this payment request is for another account");
    if (mtx.vin.empty() || mtx.vin.size() != req.spent.size() || mtx.vin.size() != req.indices.size()) throw Error("the payment request is damaged (inputs)");
    std::vector<models::Tree> trees;
    for (size_t i{0}; i < mtx.vin.size(); ++i) {
        if (req.indices[i] >= p2mr::HARDENED) throw Error("the payment request is damaged (index)");
        trees.push_back(models::BuildTree(c, req.indices[i]));
        if (req.spent[i].scriptPubKey != trees.back().ScriptPubKey()) throw Error("the payment request spends a coin that is not of this account");
        if (req.leaf >= trees.back().leaves.size()) throw Error("the payment request is damaged (leaf)");
    }
    return trees;
}

/** Signs every input as the signer at `pos`; per input {Schnorr, ML-DSA} or {SLH-DSA}. */
std::vector<std::vector<std::vector<unsigned char>>> SignAs(const models::Contract& c, const p2mr::PQSeed& seed, size_t pos,
                                                             const CMutableTransaction& mtx, const Request& req, const std::vector<models::Tree>& trees)
{
    const bool recovery{trees[0].leaves[req.leaf].recovery};
    models::CardKeys keys;
    if (!models::DeriveCardKeys(seed, c.cards.at(pos), recovery, keys)) throw Error("these recovery words do not hold this key card");
    PrecomputedTransactionData txdata;
    txdata.Init(mtx, std::vector<CTxOut>{req.spent}, /*force=*/true);
    std::vector<std::vector<std::vector<unsigned char>>> out;
    for (size_t i{0}; i < mtx.vin.size(); ++i) {
        const uint256& leaf_hash{trees[i].leaf_hashes[req.leaf]};
        const MutableTransactionSignatureCreator creator{mtx, static_cast<unsigned int>(i), req.spent[i].nValue, &txdata, SignOptions{}};
        std::vector<std::vector<unsigned char>> sigs;
        if (recovery) {
            std::vector<unsigned char> sig;
            if (!creator.CreatePQSig(&keys.slhdsa, PQAlgorithm::SLH_DSA_SHA2_128S, sig, leaf_hash)) throw Error("signing failed (SLH-DSA)");
            sigs.push_back(std::move(sig));
        } else {
            std::vector<unsigned char> schnorr, pq;
            if (!creator.CreateP2MRSchnorrSig(&keys.schnorr, schnorr, leaf_hash) ||
                !creator.CreatePQSig(&keys.mldsa, PQAlgorithm::ML_DSA_44, pq, leaf_hash)) throw Error("signing failed");
            sigs.push_back(std::move(schnorr));
            sigs.push_back(std::move(pq));
        }
        out.push_back(std::move(sigs));
    }
    return out;
}

const std::vector<std::vector<std::vector<unsigned char>>>* SigsOf(const Request& req, size_t pos)
{
    for (const auto& [p, s] : req.sigs) {
        if (p == pos) return &s;
    }
    return nullptr;
}

/** Adds this seed's missing signatures. Returns how many signers signed now. */
int AddMySignatures(const models::Contract& c, const p2mr::PQSeed& seed, Request& req, const CMutableTransaction& mtx, const std::vector<models::Tree>& trees)
{
    int added{0};
    for (const size_t pos : trees[0].leaves[req.leaf].signers) {
        if (SigsOf(req, pos) || !models::IsMine(seed, c.cards[pos])) continue;
        req.sigs.emplace_back(static_cast<uint8_t>(pos), SignAs(c, seed, pos, mtx, req, trees));
        ++added;
    }
    return added;
}

bool Complete(const Request& req, const std::vector<models::Tree>& trees)
{
    for (const size_t pos : trees[0].leaves[req.leaf].signers) {
        if (!SigsOf(req, pos)) return false;
    }
    return true;
}

/** The final transaction, checked input by input with the network's rules. */
CTransaction Finish(const Request& req, CMutableTransaction mtx, const std::vector<models::Tree>& trees)
{
    const models::Leaf& leaf{trees[0].leaves[req.leaf]};
    for (size_t i{0}; i < mtx.vin.size(); ++i) {
        std::vector<std::vector<std::vector<unsigned char>>> sigs;
        for (const size_t pos : leaf.signers) {
            const auto* s{SigsOf(req, pos)};
            if (!s || s->size() != mtx.vin.size() || (*s)[i].size() != (leaf.recovery ? 1U : 2U)) throw Error("the payment request is damaged (signatures)");
            sigs.push_back((*s)[i]);
        }
        mtx.vin[i].scriptWitness.stack = models::Witness(trees[i], req.leaf, sigs);
    }
    const CTransaction tx{mtx};
    PrecomputedTransactionData txdata;
    txdata.Init(tx, std::vector<CTxOut>{req.spent}, /*force=*/true);
    for (size_t i{0}; i < tx.vin.size(); ++i) {
        ScriptError err;
        if (!VerifyScript(tx.vin[i].scriptSig, req.spent[i].scriptPubKey, &tx.vin[i].scriptWitness, StandardSigningVerifyFlags(),
                          TransactionSignatureChecker{&tx, static_cast<unsigned int>(i), req.spent[i].nValue, txdata, MissingDataBehavior::FAIL}, &err)) {
            throw Error(strprintf("a signature does not check out (input %d: %s); was the request changed?", i, ScriptErrorString(err)));
        }
    }
    return tx;
}

/** What a request pays: shown to every signer before signing. */
UniValue Describe(const models::Contract& c, const Request& req, const CMutableTransaction& mtx, const std::vector<models::Tree>& trees)
{
    UniValue r(UniValue::VOBJ);
    const CScript change_script{req.change_index == NO_CHANGE ? CScript{} : models::BuildTree(c, req.change_index).ScriptPubKey()};
    CAmount in{0}, out{0}, paid{0};
    for (const CTxOut& o : req.spent) in += o.nValue;
    UniValue outputs(UniValue::VARR);
    for (const CTxOut& o : mtx.vout) {
        UniValue v(UniValue::VOBJ);
        v.pushKV("address", AddressOf(o.scriptPubKey));
        v.pushKV("value", o.nValue);
        const bool change{req.change_index != NO_CHANGE && o.scriptPubKey == change_script};
        v.pushKV("change", change);
        if (!change) paid += o.nValue;
        out += o.nValue;
        outputs.push_back(std::move(v));
    }
    const models::Leaf& leaf{trees[0].leaves[req.leaf]};
    int64_t weight{static_cast<int64_t>(GetSerializeSize(TX_NO_WITNESS(mtx))) * WITNESS_SCALE_FACTOR + 2};
    for (const auto& t : trees) weight += models::WitnessSize(t, req.leaf);
    r.pushKV("outputs", std::move(outputs));
    if (req.change_index != NO_CHANGE) r.pushKV("change_index", static_cast<int64_t>(req.change_index));
    r.pushKV("amount", paid);
    r.pushKV("fee", in - out);
    r.pushKV("vsize", (weight + WITNESS_SCALE_FACTOR - 1) / WITNESS_SCALE_FACTOR);
    r.pushKV("inputs", static_cast<int64_t>(mtx.vin.size()));
    r.pushKV("recovery", leaf.recovery);
    UniValue signers(UniValue::VARR), signed_by(UniValue::VARR);
    for (const size_t pos : leaf.signers) {
        signers.push_back(static_cast<int64_t>(pos));
        if (SigsOf(req, pos)) signed_by.push_back(static_cast<int64_t>(pos));
    }
    r.pushKV("signers", std::move(signers));
    r.pushKV("signed_by", std::move(signed_by));
    r.pushKV("complete", Complete(req, trees));
    return r;
}

UniValue Result(const models::Contract& c, const Request& req, const CMutableTransaction& mtx, const std::vector<models::Tree>& trees)
{
    UniValue r{Describe(c, req, mtx, trees)};
    if (Complete(req, trees)) {
        const CTransaction tx{Finish(req, mtx, trees)};
        r.pushKV("hex", EncodeHexTx(tx));
        r.pushKV("txid", tx.GetHash().GetHex());
        r.pushKV("vsize", GetVirtualTransactionSize(tx));
    } else {
        r.pushKV("request", EncodeText(REQUEST_PREFIX, req));
    }
    return r;
}

UniValue ContractSpend(const UniValue& p)
{
    RequireInit();
    const models::Contract c{ContractOf(p)};
    const p2mr::PQSeed seed{SeedOf(p)};

    // Who signs: positions of key cards (see contract_info).
    const UniValue& signers_v{Field(p, "signers")};
    if (!signers_v.isArray() || signers_v.empty()) throw Error("\"signers\" must be a list of key card positions");
    std::vector<size_t> signers;
    for (const UniValue& v : signers_v.getValues()) {
        if (!v.isNum()) throw Error("each signer is a position (number)");
        const int64_t pos{v.getInt<int64_t>()};
        if (pos < 0 || pos >= static_cast<int64_t>(c.cards.size())) throw Error("signer position out of range");
        signers.push_back(static_cast<size_t>(pos));
    }
    const bool recovery{GetBoolOr(p, "recovery", false)};
    const int leaf_pos{models::BuildTree(c, 0).Find(signers, recovery)};
    if (leaf_pos < 0) throw Error("this account cannot be spent by these signers");
    bool any_mine{false};
    for (size_t pos : signers) any_mine |= models::IsMine(seed, c.cards[pos]);
    if (!any_mine) throw Error("none of these signers' key cards comes from these recovery words");

    // Coins of the contract's addresses.
    const UniValue list{Field(p, "utxos")};
    if (!list.isArray() || list.empty()) throw Error("\"utxos\" must be a non-empty list");
    std::vector<Utxo> utxos;
    std::map<uint32_t, models::Tree> trees_by_index;
    for (const UniValue& u : list.getValues()) {
        if (!u.isObject()) throw Error("each utxo is an object");
        const auto txid{Txid::FromHex(GetStr(u, "txid"))};
        if (!txid) throw Error("utxo txid is not 64 hex digits");
        Utxo coin;
        coin.outpoint = COutPoint(*txid, static_cast<uint32_t>(GetInt(u, "vout", 0, 1'000'000)));
        coin.value = GetInt(u, "value", 1, MAX_MONEY);
        coin.branch = 0;
        coin.index = static_cast<uint32_t>(GetInt(u, "index", 0, p2mr::HARDENED - 1));
        auto it{trees_by_index.try_emplace(coin.index, models::BuildTree(c, coin.index)).first};
        coin.script = it->second.ScriptPubKey();
        for (const Utxo& other : utxos) {
            if (other.outpoint == coin.outpoint) throw Error("the same utxo is listed twice");
        }
        utxos.push_back(std::move(coin));
    }
    std::stable_sort(utxos.begin(), utxos.end(), [](const Utxo& a, const Utxo& b) { return a.value > b.value; });

    const CScript to{ScriptOfAddress(GetStr(p, "to"))};
    const bool send_all{GetBoolOr(p, "send_all", false)};
    const bool subtract_fee{send_all || GetBoolOr(p, "subtract_fee", false)};
    const CAmount amount{send_all ? 0 : GetInt(p, "amount", 1, MAX_MONEY)};
    const UniValue rate_v{Field(p, "fee_rate")};
    if (!rate_v.isNum()) throw Error("\"fee_rate\" must be a number (quanta per vB)");
    const double fee_rate{std::max(MIN_FEE_RATE, rate_v.get_real())};
    if (!(fee_rate <= MAX_FEE_RATE)) throw Error(strprintf("fee rate above %d quanta/vB: surely a mistake", MAX_FEE_RATE));
    const auto change_index{static_cast<uint32_t>(GetInt(p, "change_index", 0, p2mr::HARDENED - 1))};
    const CScript change_script{models::BuildTree(c, change_index).ScriptPubKey()};
    const int64_t witness_size{models::WitnessSize(trees_by_index.begin()->second, static_cast<size_t>(leaf_pos))};

    const Plan plan{Choose(utxos, to, change_script, amount, send_all, subtract_fee, fee_rate, [&](size_t k, const std::vector<CTxOut>& outs) {
        return EstimateVSizeWitness(k, outs, witness_size);
    })};

    {
        // Each input of a shared account carries 4 to 16 kB of signatures: too many coins make a
        // transaction the nodes do not relay.
        std::vector<CTxOut> outs{CTxOut(plan.pay, to)};
        if (plan.change > 0) outs.emplace_back(plan.change, change_script);
        if (EstimateVSizeWitness(plan.used, outs, witness_size) * WITNESS_SCALE_FACTOR > MAX_STANDARD_TX_WEIGHT) {
            throw Error(strprintf("too many coins for one payment (%d): send a smaller amount first, or move part of the coins in several payments", plan.used));
        }
    }
    const models::Leaf& leaf{trees_by_index.begin()->second.leaves[leaf_pos]};
    CMutableTransaction mtx;
    mtx.version = 2;
    mtx.nLockTime = 0;
    Request req;
    req.contract_id = c.Id();
    req.leaf = static_cast<uint8_t>(leaf_pos);
    req.change_index = plan.change > 0 ? change_index : NO_CHANGE;
    for (size_t i{0}; i < plan.used; ++i) {
        // A delayed leaf (heir, delayed emergency key) needs the BIP68 time lock in nSequence; it
        // also signals RBF.
        mtx.vin.emplace_back(utxos[i].outpoint, CScript(), leaf.delayed ? c.Sequence() : MAX_BIP125_RBF_SEQUENCE);
        req.spent.emplace_back(utxos[i].value, utxos[i].script);
        req.indices.push_back(utxos[i].index);
    }
    mtx.vout.emplace_back(plan.pay, to);
    if (plan.change > 0) {
        mtx.vout.emplace_back(plan.change, change_script);
        if (FastRandomContext().randbool()) std::swap(mtx.vout[0], mtx.vout[1]);
    }
    {
        DataStream s;
        s << TX_NO_WITNESS(mtx);
        req.tx.assign(UCharCast(s.data()), UCharCast(s.data()) + s.size());
    }
    const std::vector<models::Tree> trees{TreesOf(c, req, mtx)};
    AddMySignatures(c, seed, req, mtx, trees);
    return Result(c, req, mtx, trees);
}

/**
 * A request is only accepted if it is version 1 and, when the app says up to which address index it watches the
 * account (`max_change_index`), its change goes to an address at or below it. Otherwise a proposer could send the
 * change far beyond the addresses the other members' apps scan: it would vanish from their balance, and only the
 * proposer would know where it is (review of 3 dec. 2026).
 */
void CheckRequest(const UniValue& p, const Request& req)
{
    if (req.version != 1) throw Error(strprintf("unknown payment request version %d; update the app", req.version));
    if (req.change_index == NO_CHANGE || p.find_value("max_change_index").isNull()) return;
    const auto max_index{static_cast<uint32_t>(GetInt(p, "max_change_index", 0, p2mr::HARDENED - 1))};
    if (req.change_index > max_index) {
        throw Error(strprintf("this request sends the change to account address number %u, far beyond the ones this "
                              "phone watches (up to %u): it would disappear from the account's balance. Do not sign it",
                              req.change_index, max_index));
    }
}

UniValue RequestInfo(const UniValue& p)
{
    RequireInit();
    const models::Contract c{ContractOf(p)};
    const Request req{DecodeText<Request>(REQUEST_PREFIX, GetStr(p, "request"), "payment request")};
    CheckRequest(p, req);
    const CMutableTransaction mtx{TxOf(req)};
    const auto trees{TreesOf(c, req, mtx)};
    UniValue r{Describe(c, req, mtx, trees)};
    if (!p.find_value("mnemonic").isNull()) {
        const p2mr::PQSeed seed{SeedOf(p)};
        bool can_sign{false};
        for (const size_t pos : trees[0].leaves[req.leaf].signers) can_sign |= !SigsOf(req, pos) && models::IsMine(seed, c.cards[pos]);
        r.pushKV("can_sign", can_sign);
    }
    return r;
}

UniValue RequestSign(const UniValue& p)
{
    RequireInit();
    const models::Contract c{ContractOf(p)};
    Request req{DecodeText<Request>(REQUEST_PREFIX, GetStr(p, "request"), "payment request")};
    CheckRequest(p, req);
    const CMutableTransaction mtx{TxOf(req)};
    const auto trees{TreesOf(c, req, mtx)};
    const p2mr::PQSeed seed{SeedOf(p)};
    if (AddMySignatures(c, seed, req, mtx, trees) == 0) throw Error("nothing to sign with these recovery words: already signed, or not one of the signers");
    return Result(c, req, mtx, trees);
}

char* Copy(const std::string& s)
{
    char* out{static_cast<char*>(std::malloc(s.size() + 1))};
    if (out) std::memcpy(out, s.c_str(), s.size() + 1);
    return out;
}

} // namespace

extern "C" char* pqchw_call(const char* method, const char* params_json)
{
    UniValue reply(UniValue::VOBJ);
    try {
        std::lock_guard<std::mutex> lock{g_mutex};
        if (!method) throw Error("no method");
        UniValue params(UniValue::VOBJ);
        if (params_json && *params_json && (!params.read(params_json) || !params.isObject())) throw Error("params must be a JSON object");
        const std::string m{method};
        UniValue result;
        if (m == "init") result = Init(params);
        else if (m == "new_mnemonic") result = NewMnemonic(params);
        else if (m == "check_mnemonic") result = CheckMnemonic(params);
        else if (m == "wallet_id") result = WalletId(params);
        else if (m == "addresses") result = Addresses(params);
        else if (m == "check_address") result = CheckAddress(params);
        else if (m == "create_tx") result = CreateTx(params);
        else if (m == "key_card") result = KeyCardMethod(params);
        else if (m == "contract_create") result = ContractCreate(params);
        else if (m == "contract_info") result = ContractInfo(params);
        else if (m == "contract_addresses") result = ContractAddresses(params);
        else if (m == "contract_spend") result = ContractSpend(params);
        else if (m == "request_info") result = RequestInfo(params);
        else if (m == "request_sign") result = RequestSign(params);
        else throw Error("unknown method " + m);
        reply.pushKV("ok", true);
        reply.pushKV("result", std::move(result));
    } catch (const std::exception& e) {
        reply = UniValue(UniValue::VOBJ);
        reply.pushKV("ok", false);
        reply.pushKV("error", e.what());
    }
    return Copy(reply.write());
}

extern "C" void pqchw_free(char* str)
{
    if (!str) return;
    memory_cleanse(str, std::strlen(str));
    std::free(str);
}
