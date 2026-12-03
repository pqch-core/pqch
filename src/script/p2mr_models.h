// Copyright (c) 2026 The PQCH developers
// Distributed under the MIT software license, see the accompanying
// file COPYING or http://www.opensource.org/licenses/mit-license.php.

#ifndef BITCOIN_SCRIPT_P2MR_MODELS_H
#define BITCOIN_SCRIPT_P2MR_MODELS_H

#include <crypto/pqc/pqc.h>
#include <key.h>
#include <pubkey.h>
#include <script/p2mr.h>
#include <script/script.h>
#include <serialize.h>
#include <uint256.h>

#include <array>
#include <cstdint>
#include <string>
#include <vector>

/**
 * PQCH: ready-made wallet models (contrib/pqch/MODELOS.md). Wallet code only: every model is a P2MR
 * tree of PQ-script leaves (version 0xc2) using opcodes valid since the genesis block.
 *
 *   vault (cofre)          2 keys: daily (A) and emergency (B). A spends at any time; B can take
 *                          the coins out at any time (or after `wait`).
 *   inheritance (herança)  2 keys: owner (A) and heir (B). A spends at any time; B can spend a coin
 *                          that has not moved for `wait` (BIP68 relative time, 512-second units).
 *   family (família)       3 keys; any 2 of them spend together.
 *
 * Every hybrid (Schnorr + ML-DSA-44) leaf has an SLH-DSA-128s twin with the same signers and the
 * same timelock, for the day ML-DSA is disabled (SEGURANCA.md). Each participant brings a key card:
 * public keys from their own 24 words, at 360h/coin/4h/kh. No participant ever gets another one's
 * seed; the contract holds only public keys and a public salt seed, so anyone with the contract can
 * compute its addresses (there are no xpubs on PQCH).
 *
 * A participant's keys are the same in every address of a contract; the per-address salt in every
 * leaf keeps the addresses (and the leaf hashes revealed when spending) different. Spending reveals
 * the keys of the leaf used, so the spent addresses of one contract can be linked to each other.
 */
namespace p2mr::models {

/** Account step of the key cards: 360h/coin/KEY_ACCOUNT/kh. */
inline constexpr uint32_t KEY_ACCOUNT{4};
/** BIP68 time units: 512 seconds; 16 bits → at most 388 days. */
inline constexpr int64_t WAIT_UNIT_SECONDS{512};
inline constexpr uint32_t SEQUENCE_TYPE_TIME{1U << 22};
inline constexpr int64_t MAX_WAIT_DAYS{388};

enum class Type : uint8_t { VAULT = 1, INHERITANCE = 2, FAMILY = 3 };

/** Number of key cards a model takes. */
size_t CardCount(Type type);

/** A participant's public keys for models. */
struct KeyCard {
    uint8_t chain{0};   //!< 0 main, 1 test chains (the coin type step of the path)
    uint32_t index{0};  //!< k in 360h/coin/4h/kh
    XOnlyPubKey schnorr;
    std::vector<unsigned char> mldsa;  //!< 1312 bytes
    std::vector<unsigned char> slhdsa; //!< 32 bytes

    SERIALIZE_METHODS(KeyCard, obj) { READWRITE(obj.chain, obj.index, obj.schnorr, obj.mldsa, obj.slhdsa); }
    bool IsValid() const;
    /** Tagged hash "PQCH/model/v1/card" of the serialization. */
    uint256 Id() const;
    friend bool operator==(const KeyCard& a, const KeyCard& b) { return a.Id() == b.Id(); }
};

Path KeyCardPath(bool test_chain, uint32_t index);
/** The key card number `index` of a seed. Slow (~80 ms: the SLH-DSA key). */
[[nodiscard]] bool MakeKeyCard(const PQSeed& seed, bool test_chain, uint32_t index, KeyCard& out);
/** Whether the whole `card` (SLH-DSA key included) comes from `seed`. Slow (~80 ms), like MakeKeyCard. */
[[nodiscard]] bool IsMine(const PQSeed& seed, const KeyCard& card);

/** Private keys behind a key card. */
struct CardKeys {
    CKey schnorr;
    pqc::KeyPair mldsa;
    pqc::KeyPair slhdsa; //!< only derived when asked (slow)
};
/** Keys of `card` from `seed`; false if the card is not this seed's. */
[[nodiscard]] bool DeriveCardKeys(const PQSeed& seed, const KeyCard& card, bool with_slhdsa, CardKeys& out);

struct Contract {
    uint8_t version{1};
    Type type{Type::VAULT};
    uint8_t chain{0};
    uint16_t wait_units{0}; //!< relative timelock of the second key's leaves, in 512-second units (0: none)
    std::array<unsigned char, 32> salt_seed{};
    std::vector<KeyCard> cards;

    SERIALIZE_METHODS(Contract, obj)
    {
        uint8_t type_byte{static_cast<uint8_t>(obj.type)};
        READWRITE(obj.version, type_byte, obj.chain, obj.wait_units, obj.salt_seed, obj.cards);
        SER_READ(obj, obj.type = static_cast<p2mr::models::Type>(type_byte));
    }

    /** Empty if the contract is well formed, else what is wrong. */
    std::string Check() const;
    /** Tagged hash "PQCH/model/v1/contract" of the serialization. */
    uint256 Id() const;
    /** nSequence an input needs for a delayed leaf (0 if there is no wait). */
    uint32_t Sequence() const { return wait_units ? (SEQUENCE_TYPE_TIME | wait_units) : 0; }
    int64_t WaitSeconds() const { return int64_t{wait_units} * WAIT_UNIT_SECONDS; }
};

/** Smallest number of 512-second units covering `days` days. */
uint16_t WaitUnitsForDays(int64_t days);

struct Leaf {
    std::vector<size_t> signers; //!< positions in Contract::cards, in script order
    bool recovery{false};        //!< SLH-DSA instead of Schnorr + ML-DSA
    bool delayed{false};         //!< starts with <sequence> OP_CHECKSEQUENCEVERIFY OP_DROP
    CScript script;
};

/** The leaves of address `index`, in tree order (see the header comment for the order). */
std::vector<Leaf> Leaves(const Contract& contract, uint32_t index);

struct Tree {
    std::vector<Leaf> leaves;
    std::vector<uint256> leaf_hashes;
    std::vector<std::vector<uint256>> paths; //!< sibling hashes of each leaf, from the leaf up
    uint256 root;

    CScript ScriptPubKey() const;
    std::vector<unsigned char> Control(size_t leaf) const;
    /** Position of the leaf signed by exactly `signers` (any order) of the given kind, or -1. */
    int Find(std::vector<size_t> signers, bool recovery) const;
};

Tree BuildTree(const Contract& contract, uint32_t index);

/** Witness size of spending through `leaf` of `tree` (element count included, default sighash). */
int64_t WitnessSize(const Tree& tree, size_t leaf);

/**
 * Witness stack for `leaf`, from each signer's signatures (in leaf.signers order): for a hybrid leaf
 * {Schnorr, ML-DSA}, for a recovery leaf {SLH-DSA}.
 */
std::vector<std::vector<unsigned char>> Witness(const Tree& tree, size_t leaf, const std::vector<std::vector<std::vector<unsigned char>>>& sigs);

} // namespace p2mr::models

#endif // BITCOIN_SCRIPT_P2MR_MODELS_H
