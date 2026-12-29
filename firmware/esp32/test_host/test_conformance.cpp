// Runs the shared vectors in the repo's conformance/vectors/ against hawknet_core, the same files
// the Android library runs. passphrase-kdf.json is skipped: a Relay Peer never holds Channel keys.
#include "json.hpp"

#include "hawknet/crypto_util.hpp"
#include "hawknet/framing.hpp"
#include "hawknet/protocol.hpp"
#include "hawknet/relay_store.hpp"
#include "hawknet/sync_session.hpp"

#include <algorithm>
#include <cstdlib>
#include <iostream>
#include <string>
#include <vector>

using namespace hawknet;

namespace {

std::string g_dir;

void check(bool ok, const std::string& what) {
    if (!ok) {
        std::cerr << "conformance failure: " << what << "\n";
        std::exit(1);
    }
}

std::vector<json::Value> cases(const std::string& file) {
    auto out = json::load(g_dir + "/" + file)["cases"].array;
    check(!out.empty(), file + " has no cases");
    return out;
}

std::vector<uint8_t> from_hex(const std::string& hex) {
    check(hex.size() % 2 == 0, "odd hex length");
    std::vector<uint8_t> out;
    for (size_t i = 0; i < hex.size(); i += 2) {
        out.push_back(static_cast<uint8_t>(std::stoi(hex.substr(i, 2), nullptr, 16)));
    }
    return out;
}

template <size_t N>
std::array<uint8_t, N> array_from_hex(const std::string& hex) {
    auto bytes = from_hex(hex);
    check(bytes.size() == N, "wrong length for " + hex);
    std::array<uint8_t, N> out{};
    std::copy(bytes.begin(), bytes.end(), out.begin());
    return out;
}

template <typename Bytes>
std::string hex(const Bytes& b) {
    return to_hex(b.data(), b.size());
}

void state_digest() {
    for (const auto& c : cases("state-digest.json")) {
        check(hex(compute_state_digest(c["uuids"].strings())) == c["stateDigest"].string, "stateDigest " + c["name"].string);
    }
}

void channel_digest_and_bucket_hashes() {
    for (const auto& c : cases("channel-digest.json")) {
        const auto& name = c["name"].string;
        auto uuids = c["uuids"].strings();
        check(hex(compute_channel_digest(uuids)) == c["channelDigest"].string, "channelDigest " + name);
        auto actual = compute_bucket_hashes(uuids);
        auto expected = c["bucketHashes"].strings();
        check(expected.size() == actual.size(), "bucket count " + name);
        for (size_t i = 0; i < actual.size(); ++i) {
            check(actual[i] == std::stoul(expected[i], nullptr, 16), "bucketHashes " + name);
        }
    }
}

void bucket_index() {
    for (const auto& c : cases("bucket-index.json")) {
        check(bucket_index_for_uuid(c["uuid"].string) == c["bucket"].number, "bucket " + c["uuid"].string);
    }
}

void service_data() {
    for (const auto& c : cases("service-data.json")) {
        const auto& name = c["name"].string;
        ScanResponseData sr;
        sr.willingness = static_cast<RelayWillingness>(c["flags"].number & 3);
        sr.gatt_only = (c["flags"].number & 4) != 0;
        sr.peer_id = array_from_hex<PEER_ID_BYTES>(c["peerId"].string);
        sr.state_digest = array_from_hex<STATE_DIGEST_BYTES>(c["stateDigest"].string);
        check(hex(encode_scan_response(sr)) == c["serviceData"].string, "encode serviceData " + name);

        auto wire = from_hex(c["serviceData"].string);
        auto decoded = decode_scan_response(wire.data(), wire.size());
        check(decoded.has_value() && decoded->willingness == sr.willingness && decoded->peer_id == sr.peer_id &&
                  decoded->state_digest == sr.state_digest && decoded->gatt_only == sr.gatt_only,
              "decode serviceData " + name);
    }
}

void tiebreak() {
    for (const auto& c : cases("initiator.json")) {
        auto a = array_from_hex<PEER_ID_BYTES>(c["peerA"].string);
        auto b = array_from_hex<PEER_ID_BYTES>(c["peerB"].string);
        bool ga = (c["flagsA"].number & 4) != 0;
        bool gb = (c["flagsB"].number & 4) != 0;
        check(should_initiate(a, b, ga, gb) == (c["initiator"].string == c["peerA"].string), "initiator A");
        check(should_initiate(b, a, gb, ga) == (c["initiator"].string == c["peerB"].string), "initiator B");
    }
    for (const auto& c : cases("tiebreak.json")) {
        const auto& a = c["peerA"].string;
        const auto& b = c["peerB"].string;
        auto id_a = array_from_hex<PEER_ID_BYTES>(a);
        auto id_b = array_from_hex<PEER_ID_BYTES>(b);
        const auto& initiator = c["initiator"];
        check(should_initiate(id_a, id_b) == (!initiator.is_null() && initiator.string == a), a + " vs " + b);
        check(should_initiate(id_b, id_a) == (!initiator.is_null() && initiator.string == b), b + " vs " + a);
    }
}

void record_message() {
    for (const auto& c : cases("record-message.json")) {
        const auto& name = c["name"].string;
        Envelope env;
        env.flags = static_cast<uint8_t>(c["envelopeFlags"].number);
        env.channel_id = array_from_hex<CHANNEL_ID_BYTES>(c["channelId"].string);
        env.uuid = c["uuid"].string;
        env.created_at_ms = c["createdAtMs"].number;
        env.ttl_sec = static_cast<int32_t>(c["ttlSec"].number);
        env.max_hops = static_cast<uint8_t>(c["maxHops"].number);
        env.hop_count = static_cast<uint8_t>(c["hopCount"].number);
        env.payload_bytes = from_hex(c["payload"].string);

        auto raw = encode_envelope(env);
        check(hex(raw) == c["envelope"].string, "encode envelope " + name);

        auto expected = c["frames"].strings();
        auto mtu = static_cast<uint16_t>(c["mtu"].number);
        auto frames = chunk_message(
            FrameType::RECORD, static_cast<uint16_t>(c["transferId"].number), encode_raw_body(raw), mtu);
        check(frames.size() == expected.size(), "frame count " + name);
        for (size_t i = 0; i < frames.size(); ++i) {
            check(hex(frames[i]) == expected[i], "frame " + std::to_string(i) + " " + name);
        }

        // Received frames must reach the Relay Buffer unchanged apart from hopCount + 1.
        RelayStore store;
        SyncSession session(false, mtu, store, [](const std::vector<uint8_t>&) {});
        int64_t now = 1000;
        for (const auto& f : expected) {
            auto bytes = from_hex(f);
            check(session.on_frame(bytes.data(), bytes.size(), now), "receive " + name);
        }
        check(session.records_received() == 1 && store.has_uuid(env.uuid), "store " + name);
        if (env.ttl_sec > 0) {
            auto stored = store.get_forwardable(env.uuid, now, true);
            check(stored.has_value(), "forward " + name);
            stored->hop_count--;
            check(encode_envelope(*stored) == raw, "stored envelope " + name);
        }

        // One corrupt byte drops the RECORD but keeps the Sync Session alive.
        RelayStore corrupt_store;
        SyncSession corrupt(false, mtu, corrupt_store, [](const std::vector<uint8_t>&) {});
        for (size_t i = 0; i < expected.size(); ++i) {
            auto bytes = from_hex(expected[i]);
            if (i + 1 == expected.size()) bytes.back() ^= 0xFF;
            check(corrupt.on_frame(bytes.data(), bytes.size(), now), "corrupt RECORD ended session " + name);
        }
        check(corrupt.records_received() == 0, "stored corrupt RECORD " + name);
    }
}

}  // namespace

int main(int argc, char** argv) {
    check(argc == 2, "usage: conformance_tests <conformance/vectors>");
    g_dir = argv[1];
    state_digest();
    channel_digest_and_bucket_hashes();
    bucket_index();
    service_data();
    tiebreak();
    record_message();
    std::cout << "All conformance vectors passed.\n";
    return 0;
}
