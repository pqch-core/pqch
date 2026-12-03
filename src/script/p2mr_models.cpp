// Copyright (c) 2026 The PQCH developers
// Distributed under the MIT software license, see the accompanying
// file COPYING or http://www.opensource.org/licenses/mit-license.php.

#include <script/p2mr_models.h>

#include <crypto/hmac_sha512.h>
#include <hash.h>
#include <script/interpreter.h>
#include <support/cleanse.h>
#include <tinyformat.h>

#include <algorithm>
#include <set>

namespace p2mr::models {
namespace {

constexpr std::string_view LABEL_SALT{"PQCH/model/v1/salt"};
constexpr size_t SCHNORR_SIG_SIZE{64};

uint256 Tagged(const std::string& tag, const auto& obj)
{
    HashWriter h{TaggedHash(tag)};
    h << obj;
    return h.GetSHA256();
}

std::array<unsigned char, SALT_SIZE> AddressSalt(const Contract& contract, uint32_t index)
{
    CHMAC_SHA512 h{contract.salt_seed.data(), contract.salt_seed.size()};
    h.Write(reinterpret_cast<const unsigned char*>(LABEL_SALT.data()), LABEL_SALT.size());
    const unsigned char be[4]{static_cast<unsigned char>(index >> 24), static_cast<unsigned char>(index >> 16),
                              static_cast<unsigned char>(index >> 8), static_cast<unsigned char>(index)};
    h.Write(be, 4);
    unsigned char buf[CHMAC_SHA512::OUTPUT_SIZE];
    h.Finalize(buf);
    std::array<unsigned char, SALT_SIZE> salt;
    std::copy(buf, buf + SALT_SIZE, salt.begin());
    return salt;
}

Leaf MakeLeaf(const Contract& c, const std::array<unsigned char, SALT_SIZE>& salt, std::vector<size_t> signers, bool recovery, bool delayed)
{
    Leaf leaf;
    leaf.signers = std::move(signers);
    leaf.recovery = recovery;
    leaf.delayed = delayed && c.wait_units != 0;
    if (leaf.delayed) leaf.script << int64_t{c.Sequence()} << OP_CHECKSEQUENCEVERIFY << OP_DROP;
    leaf.script << std::vector<unsigned char>(salt.begin(), salt.end()) << OP_DROP;
    for (size_t i{0}; i < leaf.signers.size(); ++i) {
        const KeyCard& k{c.cards.at(leaf.signers[i])};
        const bool last{i + 1 == leaf.signers.size()};
        if (recovery) {
            leaf.script << k.slhdsa << (last ? OP_CHECKSIGSLHDSA : OP_CHECKSIGSLHDSAVERIFY);
        } else {
            leaf.script << ToByteVector(k.schnorr) << OP_CHECKSIGVERIFY << k.mldsa << (last ? OP_CHECKSIGMLDSA : OP_CHECKSIGMLDSAVERIFY);
        }
    }
    return leaf;
}

uint256 Build(const std::vector<uint256>& hashes, size_t begin, size_t end, std::vector<std::vector<uint256>>& paths)
{
    if (end - begin == 1) return hashes[begin];
    const size_t mid{begin + (end - begin + 1) / 2};
    const uint256 left{Build(hashes, begin, mid, paths)};
    const uint256 right{Build(hashes, mid, end, paths)};
    for (size_t i{begin}; i < mid; ++i) paths[i].push_back(right);
    for (size_t i{mid}; i < end; ++i) paths[i].push_back(left);
    return ComputeTapbranchHash(left, right);
}

int64_t Item(size_t size) { return GetSizeOfCompactSize(size) + size; }

} // namespace

size_t CardCount(Type type)
{
    switch (type) {
    case Type::VAULT: return 2;
    case Type::INHERITANCE: return 2;
    case Type::FAMILY: return 3;
    }
    return 0;
}

bool KeyCard::IsValid() const
{
    return chain <= 1 && index < HARDENED && schnorr.IsFullyValid() && mldsa.size() == pqc::MLDSA44_PUBKEY_SIZE &&
           slhdsa.size() == pqc::SLHDSA128S_PUBKEY_SIZE;
}

uint256 KeyCard::Id() const { return Tagged("PQCH/model/v1/card", *this); }

Path KeyCardPath(bool test_chain, uint32_t index)
{
    return {360 | HARDENED, (test_chain ? 1U : 0U) | HARDENED, KEY_ACCOUNT | HARDENED, index | HARDENED};
}

bool MakeKeyCard(const PQSeed& seed, bool test_chain, uint32_t index, KeyCard& out)
{
    if (index >= HARDENED) return false;
    const Path path{KeyCardPath(test_chain, index)};
    LeafAKeys keys;
    if (!DeriveLeafAKeys(seed, path, keys)) return false;
    Path recovery_path{path};
    recovery_path.push_back(RECOVERY_KEY_INDEX | HARDENED);
    out.chain = test_chain ? 1 : 0;
    out.index = index;
    out.schnorr = XOnlyPubKey{keys.schnorr.GetPubKey()};
    out.mldsa = keys.mldsa.pubkey;
    return DeriveRecoveryPubKey(seed, recovery_path, out.slhdsa) && out.IsValid();
}

bool IsMine(const PQSeed& seed, const KeyCard& card)
{
    // The whole card, the SLH-DSA key included: a card whose Schnorr and ML-DSA keys are ours but whose
    // SLH-DSA key was swapped on the way would put someone else's key in the SLH-DSA leaves, which can be
    // spent today. Such a card is not ours, so the app refuses the contract (review of 3 dec. 2026).
    KeyCard mine;
    if (!MakeKeyCard(seed, card.chain == 1, card.index, mine)) return false;
    return mine.schnorr == card.schnorr && mine.mldsa == card.mldsa && mine.slhdsa == card.slhdsa;
}

bool DeriveCardKeys(const PQSeed& seed, const KeyCard& card, bool with_slhdsa, CardKeys& out)
{
    if (card.index >= HARDENED) return false;
    const Path path{KeyCardPath(card.chain == 1, card.index)};
    LeafAKeys keys;
    if (!DeriveLeafAKeys(seed, path, keys)) return false;
    if (XOnlyPubKey{keys.schnorr.GetPubKey()} != card.schnorr || keys.mldsa.pubkey != card.mldsa) return false;
    out.schnorr = std::move(keys.schnorr);
    out.mldsa = std::move(keys.mldsa);
    if (with_slhdsa) {
        Path recovery_path{path};
        recovery_path.push_back(RECOVERY_KEY_INDEX | HARDENED);
        if (!DeriveRecoveryKey(seed, recovery_path, out.slhdsa) || out.slhdsa.pubkey != card.slhdsa) return false;
    }
    return true;
}

std::string Contract::Check() const
{
    if (version != 1) return strprintf("unknown contract version %d", version);
    if (type != Type::VAULT && type != Type::INHERITANCE && type != Type::FAMILY) return "unknown contract type";
    if (chain > 1) return "unknown chain";
    if (cards.size() != CardCount(type)) return strprintf("this model takes %d key cards", CardCount(type));
    std::set<uint256> seen;
    for (const KeyCard& card : cards) {
        if (!card.IsValid()) return "invalid key card";
        if (card.chain != chain) return "a key card is for another network";
        if (!seen.insert(card.Id()).second) return "the same key card appears twice";
    }
    for (const KeyCard& card : cards) {
        for (const KeyCard& other : cards) {
            if (&other != &card && (other.schnorr == card.schnorr || other.mldsa == card.mldsa || other.slhdsa == card.slhdsa)) {
                return "two key cards share a key";
            }
        }
    }
    if (type == Type::INHERITANCE && wait_units == 0) return "an inheritance needs a waiting time";
    if (type == Type::FAMILY && wait_units != 0) return "a family account has no waiting time";
    return "";
}

uint256 Contract::Id() const { return Tagged("PQCH/model/v1/contract", *this); }

uint16_t WaitUnitsForDays(int64_t days)
{
    if (days <= 0) return 0;
    const int64_t units{(days * 86400 + WAIT_UNIT_SECONDS - 1) / WAIT_UNIT_SECONDS};
    return static_cast<uint16_t>(std::min<int64_t>(units, 0xFFFF));
}

std::vector<Leaf> Leaves(const Contract& c, uint32_t index)
{
    const auto salt{AddressSalt(c, index)};
    std::vector<Leaf> leaves;
    switch (c.type) {
    case Type::VAULT:
    case Type::INHERITANCE:
        // Daily key at any time; second key (emergency or heir) at any time or after the wait.
        leaves.push_back(MakeLeaf(c, salt, {0}, false, false));
        leaves.push_back(MakeLeaf(c, salt, {1}, false, true));
        leaves.push_back(MakeLeaf(c, salt, {0}, true, false));
        leaves.push_back(MakeLeaf(c, salt, {1}, true, true));
        break;
    case Type::FAMILY:
        for (const bool recovery : {false, true}) {
            leaves.push_back(MakeLeaf(c, salt, {0, 1}, recovery, false));
            leaves.push_back(MakeLeaf(c, salt, {0, 2}, recovery, false));
            leaves.push_back(MakeLeaf(c, salt, {1, 2}, recovery, false));
        }
        break;
    }
    return leaves;
}

CScript Tree::ScriptPubKey() const
{
    return CScript() << OP_1 << std::vector<unsigned char>(root.begin(), root.end());
}

std::vector<unsigned char> Tree::Control(size_t leaf) const
{
    std::vector<unsigned char> control{static_cast<unsigned char>(P2MR_LEAF_PQSCRIPT | 1)};
    for (const uint256& node : paths.at(leaf)) control.insert(control.end(), node.begin(), node.end());
    return control;
}

int Tree::Find(std::vector<size_t> signers, bool recovery) const
{
    std::sort(signers.begin(), signers.end());
    for (size_t i{0}; i < leaves.size(); ++i) {
        std::vector<size_t> s{leaves[i].signers};
        std::sort(s.begin(), s.end());
        if (s == signers && leaves[i].recovery == recovery) return static_cast<int>(i);
    }
    return -1;
}

Tree BuildTree(const Contract& contract, uint32_t index)
{
    Tree t;
    t.leaves = Leaves(contract, index);
    for (const Leaf& leaf : t.leaves) t.leaf_hashes.push_back(ComputeTapleafHash(P2MR_LEAF_PQSCRIPT, leaf.script));
    t.paths.resize(t.leaves.size());
    t.root = Build(t.leaf_hashes, 0, t.leaf_hashes.size(), t.paths);
    return t;
}

int64_t WitnessSize(const Tree& tree, size_t leaf)
{
    const Leaf& l{tree.leaves.at(leaf)};
    const size_t sigs_per_signer{l.recovery ? 1U : 2U};
    int64_t size{static_cast<int64_t>(GetSizeOfCompactSize(l.signers.size() * sigs_per_signer + 2))};
    for (size_t i{0}; i < l.signers.size(); ++i) {
        if (l.recovery) {
            size += Item(pqc::SLHDSA128S_SIG_SIZE);
        } else {
            size += Item(SCHNORR_SIG_SIZE) + Item(pqc::MLDSA44_SIG_SIZE);
        }
    }
    return size + Item(l.script.size()) + Item(tree.Control(leaf).size());
}

std::vector<std::vector<unsigned char>> Witness(const Tree& tree, size_t leaf, const std::vector<std::vector<std::vector<unsigned char>>>& sigs)
{
    const Leaf& l{tree.leaves.at(leaf)};
    // Script order: first signer's Schnorr, its ML-DSA, second signer's... The first one checked is
    // on top of the stack, so the witness lists them in reverse.
    std::vector<std::vector<unsigned char>> in_order;
    for (const auto& signer : sigs) {
        for (const auto& sig : signer) in_order.push_back(sig);
    }
    std::vector<std::vector<unsigned char>> stack(in_order.rbegin(), in_order.rend());
    stack.emplace_back(l.script.begin(), l.script.end());
    stack.push_back(tree.Control(leaf));
    return stack;
}

} // namespace p2mr::models
