idf_component_register(
    SRCS
        "src/crypto_util.cpp"
        "src/framing.cpp"
        "src/protocol.cpp"
        "src/relay_store.cpp"
        "src/sync_session.cpp"
    INCLUDE_DIRS "include"
    REQUIRES espressif__zlib
)
