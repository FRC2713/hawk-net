CXX ?= clang++
CXXFLAGS := -std=c++17 -Wall -Wextra -Werror -O2 -Icomponents/hawknet_core/include
LDFLAGS := -lz

CORE_SRCS := \
	components/hawknet_core/src/crypto_util.cpp \
	components/hawknet_core/src/framing.cpp \
	components/hawknet_core/src/protocol.cpp \
	components/hawknet_core/src/relay_store.cpp \
	components/hawknet_core/src/sync_session.cpp

TEST_BIN := test_host/hawknet_tests

.PHONY: test clean

test: $(TEST_BIN)
	./$(TEST_BIN)

$(TEST_BIN): $(CORE_SRCS) test_host/test_protocol.cpp
	$(CXX) $(CXXFLAGS) $^ -o $@ $(LDFLAGS)

clean:
	rm -f $(TEST_BIN)
