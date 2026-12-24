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
CONFORMANCE_BIN := test_host/conformance_tests
VECTORS := ../../conformance/vectors
HEADERS := $(wildcard components/hawknet_core/include/hawknet/*.hpp test_host/*.hpp)

.PHONY: test clean

test: $(TEST_BIN) $(CONFORMANCE_BIN)
	./$(TEST_BIN)
	./$(CONFORMANCE_BIN) $(VECTORS)

$(TEST_BIN): $(CORE_SRCS) test_host/test_protocol.cpp $(HEADERS)
	$(CXX) $(CXXFLAGS) $(filter %.cpp,$^) -o $@ $(LDFLAGS)

$(CONFORMANCE_BIN): $(CORE_SRCS) test_host/test_conformance.cpp $(HEADERS)
	$(CXX) $(CXXFLAGS) $(filter %.cpp,$^) -o $@ $(LDFLAGS)

clean:
	rm -f $(TEST_BIN) $(CONFORMANCE_BIN)
