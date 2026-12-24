#include "hawknet/crypto_util.hpp"
#include "hawknet/framing.hpp"
#include "hawknet/protocol.hpp"
#include "hawknet/relay_store.hpp"
#include "hawknet/sync_session.hpp"

#include <cassert>
#include <cstdio>
#include <iostream>
#include <queue>

using namespace hawknet;

namespace {

Envelope make_test_envelope(
    const ChannelId& ch,
    const std::string& uuid,
    int64_t created_at_ms,
    uint8_t hop_count = 0,
    size_t payload_size = 64) {
    Envelope env;
    env.protocol_version = PROTOCOL_VERSION;
    env.flags = 0;
    env.channel_id = ch;
    env.uuid = uuid;
    env.created_at_ms = created_at_ms;
    env.ttl_sec = 7200;
    env.max_hops = 8;
    env.hop_count = hop_count;
    env.payload_bytes.resize(payload_size);
    for (size_t i = 0; i < payload_size; ++i) {
        env.payload_bytes[i] = static_cast<uint8_t>((i * 37 + uuid.size()) & 0xFF);
    }
    return env;
}

void test_pairwise_hash_vectors() {
    // PROTOCOL.md Section 2 test vectors:
    // (00000001, 00000002): SHA-256[0] = 0x0f (bit 0 = 1) -> 00000002 initiates
    PeerId a1 = {0x00, 0x00, 0x00, 0x01};
    PeerId b1 = {0x00, 0x00, 0x00, 0x02};
    assert(!should_initiate(a1, b1));
    assert(should_initiate(b1, a1));
    assert(!should_initiate(a1, a1));

    // (0fffffff, f0000001): SHA-256[0] = 0xa4 (bit 0 = 0) -> 0fffffff initiates
    PeerId a2 = {0x0f, 0xff, 0xff, 0xff};
    PeerId b2 = {0xf0, 0x00, 0x00, 0x01};
    assert(should_initiate(a2, b2));
    assert(!should_initiate(b2, a2));
}

void test_empty_digests_and_buckets() {
    // PROTOCOL.md Section 6:
    // empty channelDigest = e3b0c44298fc1c14
    // empty bucket hash   = 0xe3b0c442
    auto cd = compute_channel_digest({});
    assert(to_hex(cd.data(), cd.size()) == "e3b0c44298fc1c14");

    auto sd = compute_state_digest({});
    assert(to_hex(sd.data(), sd.size()) == "e3b0c44298fc1c");

    auto buckets = compute_bucket_hashes({});
    for (uint32_t bh : buckets) {
        assert(bh == 0xe3b0c442U);
    }
}

void test_scan_response_codec() {
    ScanResponseData sr;
    sr.protocol_version = 1;
    sr.willingness = RelayWillingness::BACKBONE;
    sr.peer_id = {0xde, 0xad, 0xbe, 0xef};
    sr.state_digest = {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07};

    auto encoded = encode_scan_response(sr);
    assert(encoded[0] == 0x13);

    auto decoded = decode_scan_response(encoded.data(), encoded.size());
    assert(decoded.has_value());
    assert(decoded->protocol_version == 1);
    assert(decoded->willingness == RelayWillingness::BACKBONE);
    assert(decoded->peer_id == sr.peer_id);
    assert(decoded->state_digest == sr.state_digest);

    // Reject wrong version
    encoded[0] = 0x23;
    assert(!decode_scan_response(encoded.data(), encoded.size()).has_value());
}

void test_gzip_and_framing() {
    assert(max_chunk_for_mtu(23) == 12);
    assert(max_chunk_for_mtu(185) == 174);
    assert(max_chunk_for_mtu(517) == 504);

    // gzip bodies round-trip
    std::vector<uint8_t> big(70000);
    for (size_t i = 0; i < big.size(); ++i) {
        big[i] = static_cast<uint8_t>((i * 131) & 0xFF);
    }
    std::vector<uint8_t> body;
    assert(encode_compressed_body(big, body));
    std::vector<uint8_t> decoded;
    assert(decode_compressed_body(body, decoded, MAX_DECOMPRESSED_BYTES));
    assert(decoded == big);

    // CRC corruption must be rejected
    body[0] ^= 0xFF;
    assert(!decode_compressed_body(body, decoded, MAX_DECOMPRESSED_BYTES));

    // Raw RECORD bodies round-trip, and reject corruption and truncation
    body = encode_raw_body(big);
    assert(body.size() == big.size() + 4);
    assert(decode_raw_body(body, decoded));
    assert(decoded == big);
    body[10] ^= 0xFF;
    assert(!decode_raw_body(body, decoded));
    assert(!decode_raw_body({0x00, 0x00, 0x00}, decoded));

    // Chunking and reassembly round-trip
    body[10] ^= 0xFF;
    auto frames = chunk_message(FrameType::RECORD, 42, body, 517);
    assert(frames.size() > 1);
    FrameReassembler reasm;
    std::optional<CompleteMessage> done;
    for (const auto& f : frames) {
        done = reasm.feed(f.data(), f.size());
    }
    assert(done.has_value());
    assert(done->frame_type == FrameType::RECORD);
    assert(done->transfer_id == 42);
    assert(done->body == body);
}

void test_bucketed_sync_session_end_to_end() {
    RelayStore store_a;
    RelayStore store_b;
    ChannelId ch1 = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88};

    // Insert 40 Records (> 32 inline threshold) into store_a to trigger BUCKET_REQ + BUCKET_UUIDS.
    int64_t now = 100000;
    for (int i = 0; i < 40; ++i) {
        std::string uuid = "rec-" + std::to_string(1000 + i);
        auto env = make_test_envelope(ch1, uuid, now + i * 10, 0, 128);
        assert(store_a.accept_record(env, now));
    }
    assert(store_a.stats().record_count == 40);
    assert(store_b.stats().record_count == 0);

    std::queue<std::vector<uint8_t>> a_to_b;
    std::queue<std::vector<uint8_t>> b_to_a;

    SyncSession sess_a(true, 517, store_a, [&](const std::vector<uint8_t>& f) { a_to_b.push(f); });
    SyncSession sess_b(false, 517, store_b, [&](const std::vector<uint8_t>& f) { b_to_a.push(f); });

    sess_a.start(now);
    sess_b.start(now);

    while (!a_to_b.empty() || !b_to_a.empty()) {
        while (!a_to_b.empty()) {
            auto f = std::move(a_to_b.front());
            a_to_b.pop();
            assert(sess_b.on_frame(f.data(), f.size(), now));
        }
        while (!b_to_a.empty()) {
            auto f = std::move(b_to_a.front());
            b_to_a.pop();
            assert(sess_a.on_frame(f.data(), f.size(), now));
        }
    }

    assert(sess_a.is_complete());
    assert(sess_b.is_complete());
    assert(sess_a.records_sent() == 40);
    assert(sess_b.records_received() == 40);
    assert(store_b.stats().record_count == 40);
    assert(store_a.state_digest(now) == store_b.state_digest(now));

    // Verify hopCount incremented (+1 on store_a, +1 again on store_b => 2)
    auto rec_b = store_b.get_forwardable("rec-1000", now, false);
    assert(rec_b.has_value());
    assert(rec_b->hop_count == 2);
}

void test_spray_and_focus_and_scheduler_antiloop() {
    RelayStore store;
    ChannelId ch = {0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff, 0x00, 0x11};
    int64_t now = 50000;

    // hopCount == 3 without gradient must be rejected
    auto deep_env = make_test_envelope(ch, "deep-1", now, 3, 64);
    assert(!store.accept_record(deep_env, now));

    // Encountering a subscribed Peer creates a positive gradient
    Manifest m;
    ManifestChannel mc;
    mc.channel_id = ch;
    mc.is_subscribed = true;
    mc.min_hops_to_subscriber = 0;
    mc.encounter_score = 255;
    m.channels.push_back(mc);
    store.update_encounters_from_manifest(m, now);
    assert(store.decayed_encounter_score(ch, now) > 0);
    assert(store.accept_record(deep_env, now));

    // Scheduler anti-loop test
    PeerId local_id = {0x00, 0x00, 0x00, 0x02};   // initiates against 00000001
    PeerId remote_id = {0x00, 0x00, 0x00, 0x01};
    PeerScheduler sched(local_id);

    StateDigest local_d = {1, 2, 3, 4, 5, 6, 7};
    StateDigest remote_d1 = {9, 9, 9, 9, 9, 9, 9};
    ScanResponseData sr{1, RelayWillingness::NORMAL, remote_id, remote_d1};
    std::array<uint8_t, 6> addr = {1, 2, 3, 4, 5, 6};

    sched.on_peer_seen(sr, addr, 0, -65, now, local_d);
    assert(sched.select_next_sync_target(local_d, now).has_value());

    // After clean sync, same remote digest is suppressed
    sched.on_sync_finished(remote_id, remote_d1, true, now);
    assert(!sched.select_next_sync_target(local_d, now + 10000).has_value());

    // Once remote advertises a new digest, scheduler immediately re-selects it
    sr.state_digest = {8, 8, 8, 8, 8, 8, 8};
    sched.on_peer_seen(sr, addr, 0, -65, now + 11000, local_d);
    assert(sched.select_next_sync_target(local_d, now + 11000).has_value());
}

}  // namespace

int main() {
    test_pairwise_hash_vectors();
    test_empty_digests_and_buckets();
    test_scan_response_codec();
    test_gzip_and_framing();
    test_bucketed_sync_session_end_to_end();
    test_spray_and_focus_and_scheduler_antiloop();
    std::cout << "All hawk-net v1 host protocol tests passed.\n";
    return 0;
}
