"""Writes the HawkNet v1 conformance vectors in conformance/vectors/.

This is a second, independent implementation of the PROTOCOL.md rules it covers,
written straight from the spec with only the Python standard library. The Android
library's tests load the same JSON files, so the two implementations check each other.

Usage: python3 conformance/tools/generate_vectors.py
"""

import argparse
import hashlib
import json
import struct
import zlib
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / "vectors"

PROTOCOL_VERSION = 1
DIGEST_BYTES = 7
CHANNEL_DIGEST_BYTES = 8
BUCKET_COUNT = 16
BUCKET_HASH_BYTES = 4
PBKDF2_SALT = b"hawknet-v1-channel-key-derivation"
PBKDF2_ITERATIONS = 600_000
CHANNEL_ID_DOMAIN = b"hawknet-v1-channel-id:"
FRAME_RECORD = 0x03
FRAME_HEADER_BYTES = 8


def sha256_over_sorted(uuids):
    return hashlib.sha256("\n".join(sorted(uuids)).encode("utf-8")).digest()


def state_digest(uuids):
    return sha256_over_sorted(uuids)[:DIGEST_BYTES].hex()


def channel_digest(uuids):
    return sha256_over_sorted(uuids)[:CHANNEL_DIGEST_BYTES].hex()


def bucket_for_uuid(uuid):
    return hashlib.sha256(uuid.encode("utf-8")).digest()[0] >> 4


def bucket_hashes(uuids):
    buckets = [[] for _ in range(BUCKET_COUNT)]
    for u in uuids:
        buckets[bucket_for_uuid(u)].append(u)
    return [sha256_over_sorted(b)[:BUCKET_HASH_BYTES].hex() for b in buckets]


def service_data(peer_id_hex, digest_hex, flags):
    return (bytes([(PROTOCOL_VERSION << 4) | (flags & 0x0F)]) + bytes.fromhex(peer_id_hex) + bytes.fromhex(digest_hex)).hex()


GATT_ONLY_FLAG = 0x04


def initiator(a, b):
    if a == b:
        return None
    lo, hi = sorted([a, b])
    h = hashlib.sha256(bytes.fromhex(lo) + bytes.fromhex(hi)).digest()
    return hi if h[0] & 0x01 else lo


def derive_passphrase_key(passphrase):
    key = hashlib.pbkdf2_hmac("sha256", passphrase.encode("utf-8"), PBKDF2_SALT, PBKDF2_ITERATIONS, dklen=32)
    channel_id = hashlib.sha256(CHANNEL_ID_DOMAIN + key).digest()[:8]
    return key.hex(), channel_id.hex()


def envelope(c):
    uuid = c["uuid"].encode("utf-8")
    payload = bytes.fromhex(c["payload"])
    return (
        bytes([PROTOCOL_VERSION, c["envelopeFlags"]])
        + bytes.fromhex(c["channelId"])
        + bytes([len(uuid)])
        + uuid
        + struct.pack(">qiBBi", c["createdAtMs"], c["ttlSec"], c["maxHops"], c["hopCount"], len(payload))
        + payload
    )


def frames(frame_type, transfer_id, body, mtu):
    max_chunk = max(min(max(mtu - 3, 20), 512) - FRAME_HEADER_BYTES, 12)
    chunks = [body[i : i + max_chunk] for i in range(0, len(body), max_chunk)] or [b""]
    return [
        struct.pack(">BBHHH", PROTOCOL_VERSION, frame_type, transfer_id, i, len(chunks)) + chunk
        for i, chunk in enumerate(chunks)
    ]


def record_case(name, mtu, transfer_id, **fields):
    env = envelope(fields)
    # RECORD bodies are CRC32 || raw Envelope: never gzipped, unlike every other message.
    body = struct.pack(">I", zlib.crc32(env)) + env
    return {
        "name": name,
        **fields,
        "envelope": env.hex(),
        "mtu": mtu,
        "transferId": transfer_id,
        "frames": [f.hex() for f in frames(FRAME_RECORD, transfer_id, body, mtu)],
    }


def initiator_with_flags(a, flags_a, b, flags_b):
    if a == b:
        return None
    a_gatt_only = bool(flags_a & GATT_ONLY_FLAG)
    b_gatt_only = bool(flags_b & GATT_ONLY_FLAG)
    if a_gatt_only != b_gatt_only:
        return a if a_gatt_only else b
    return initiator(a, b)


def uuid_n(n):
    return f"00000000-0000-0000-0000-{n:012d}"


UUID_SETS = {
    "empty": [],
    "single": ["uuid-1"],
    "two_unsorted": ["bbb", "aaa"],
    "three": ["aaa", "bbb", "ccc"],
    "uuid4_style": [
        "7d444840-9dc0-11d1-b245-5ffdce74fad2",
        "11111111-0000-0000-0000-000000000001",
        "e902893a-9d22-3c7e-a7b8-d6e313b71d9f",
    ],
    "forty_records": [uuid_n(i) for i in range(40)],
}


def write(name, section, description, cases):
    doc = {"spec": f"PROTOCOL.md {section}", "description": description, "cases": cases}
    (OUT / name).write_text(json.dumps(doc, indent=2, ensure_ascii=False) + "\n")


def main():
    OUT.mkdir(parents=True, exist_ok=True)

    write(
        "state-digest.json",
        "§2 State Digest computation",
        "Record UUIDs (in any order) -> 7-byte State Digest as lowercase hex.",
        [{"name": k, "uuids": v, "stateDigest": state_digest(v)} for k, v in UUID_SETS.items()],
    )

    write(
        "channel-digest.json",
        "§6 channelDigest and bucket hashes",
        "Record UUIDs (in any order) -> 8-byte channelDigest and 16 four-byte bucket hashes, all lowercase hex.",
        [
            {"name": k, "uuids": v, "channelDigest": channel_digest(v), "bucketHashes": bucket_hashes(v)}
            for k, v in UUID_SETS.items()
        ],
    )

    write(
        "bucket-index.json",
        "§6 Bucket partitioning",
        "Record UUID -> Manifest bucket index (0..15).",
        [{"uuid": u, "bucket": bucket_for_uuid(u)} for u in UUID_SETS["uuid4_style"] + UUID_SETS["forty_records"][:16]],
    )

    write(
        "service-data.json",
        "§2 Advertising and the 12-byte Beacon",
        "Peer ID + State Digest + 4-bit flags -> 12-byte Beacon as lowercase hex. The same bytes go in the "
        "Scan Response Service Data and the BEACON characteristic value. flags bits 0..1 = Relay Willingness, "
        "bit 2 = GATT-only.",
        [
            {"name": name, "peerId": pid, "stateDigest": dg, "flags": fl, "serviceData": service_data(pid, dg, fl)}
            for name, pid, dg, fl in [
                ("normal", "a1b2c3d4", state_digest(["uuid-1"]), 0x01),
                ("minimal", "00000001", state_digest([]), 0x00),
                ("preferred", "deadbeef", state_digest(["aaa", "bbb"]), 0x02),
                ("backbone", "ffffffff", state_digest(["aaa", "bbb", "ccc"]), 0x03),
                ("gatt_only_normal", "1a2b3c4d", state_digest(["uuid-1"]), GATT_ONLY_FLAG | 0x01),
                ("gatt_only_minimal", "00000002", state_digest([]), GATT_ONLY_FLAG | 0x00),
            ]
        ],
    )

    pairs = [
        ("00000001", "00000002"),
        ("0fffffff", "f0000001"),
        ("a1b2c3d4", "a1b2c3d5"),
        ("00000000", "ffffffff"),
        ("12345678", "87654321"),
        ("deadbeef", "cafebabe"),
        ("abcdef01", "abcdef01"),
    ]
    write(
        "tiebreak.json",
        "§2 Peer discovery and deterministic tie-breaking",
        "Two Peer IDs -> the Peer ID that opens the GATT connection (null when the IDs are equal). "
        "Check both orderings: each Peer must reach the same answer.",
        [{"peerA": a, "peerB": b, "initiator": initiator(a, b)} for a, b in pairs],
    )

    passphrases = [
        "red-hawks-2713",
        "team-2713-pit-scouts",
    ]
    kdf_cases = []
    for p in passphrases:
        key_hex, ch_id_hex = derive_passphrase_key(p)
        kdf_cases.append({"passphrase": p, "keyHex": key_hex, "channelIdHex": ch_id_hex})
    write(
        "passphrase-kdf.json",
        "§4 Channel keys and passphrase derivation",
        "Passphrase -> 32-byte key (PBKDF2-HMAC-SHA256, 600,000 iterations) and 8-byte opaque channelId.",
        kdf_cases,
    )

    # Stand-in for a sealed payload (12B IV || ciphertext || 16B tag): relays never look inside it.
    def sealed(n):
        return bytes((i * 131 + 7) & 0xFF for i in range(n)).hex()

    channel_id = kdf_cases[0]["channelIdHex"]
    write(
        "record-message.json",
        "§3 framing and §5 Binary Envelope format",
        "Envelope fields -> raw Envelope and the complete RECORD frames for one MTU, as lowercase hex. "
        "payload is an opaque stand-in and does not decrypt.",
        [
            record_case(
                "single_frame", 517, 1, envelopeFlags=0, channelId=channel_id, uuid=UUID_SETS["uuid4_style"][0],
                createdAtMs=1_798_116_300_000, ttlSec=7200, maxHops=8, hopCount=0, payload=sealed(64),
            ),
            record_case(
                "compressed_flag_multi_frame", 185, 513, envelopeFlags=1, channelId=channel_id,
                uuid=UUID_SETS["uuid4_style"][2], createdAtMs=1_798_116_300_123, ttlSec=3600, maxHops=8, hopCount=2,
                payload=sealed(700),
            ),
            record_case(
                "minimum_mtu_and_payload", 23, 65535, envelopeFlags=0, channelId="0011223344556677", uuid="uuid-1",
                createdAtMs=0, ttlSec=0, maxHops=255, hopCount=1, payload=sealed(28),
            ),
        ],
    )


    flagged = [
        # (peerA, flagsA, peerB, flagsB): Pairwise-Hash would pick the second Peer in the first two rows.
        ("00000001", GATT_ONLY_FLAG | 0x01, "00000002", 0x01),
        ("0fffffff", 0x03, "f0000001", GATT_ONLY_FLAG | 0x01),
        ("00000001", GATT_ONLY_FLAG | 0x01, "00000002", GATT_ONLY_FLAG | 0x01),
        ("0fffffff", GATT_ONLY_FLAG | 0x00, "f0000001", GATT_ONLY_FLAG | 0x02),
        ("12345678", 0x01, "87654321", 0x02),
        ("deadbeef", GATT_ONLY_FLAG | 0x01, "deadbeef", 0x01),
    ]
    write(
        "initiator.json",
        "§2 Peer discovery and deterministic tie-breaking",
        "Two Beacons' Peer IDs and 4-bit flags -> the Peer ID that opens the GATT connection (null when the IDs "
        "are equal). If exactly one Peer has the GATT-only flag (bit 2, 0x04) it initiates; otherwise Pairwise-Hash "
        "decides. Relay Willingness bits never affect the answer. Check both orderings.",
        [
            {"peerA": a, "flagsA": fa, "peerB": b, "flagsB": fb, "initiator": initiator_with_flags(a, fa, b, fb)}
            for a, fa, b, fb in flagged
        ],
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=OUT)
    OUT = parser.parse_args().output
    main()
