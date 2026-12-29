# Shortcuts only: each part keeps its own build tool.
.PHONY: test android firmware conformance site

test: conformance android firmware

android:
	cd android && ./gradlew testDebugUnitTest

# Host tests; see firmware/esp32/README.md to build and flash the board.
firmware:
	$(MAKE) -C firmware/esp32 test

conformance:
	@tmp=$$(mktemp -d) || exit 1; trap 'rm -rf "$$tmp"' EXIT; \
	python3 conformance/tools/generate_vectors.py --output "$$tmp" && diff -ru conformance/vectors "$$tmp"

site:
	cd site && npm ci && npm run check && npm run build

.PHONY: apple apple-interop
apple:
	swift test

apple-interop: apple
	bundle="$$(swift build --show-bin-path)/HawkNetTests.xctest" && cd android && HAWKNET_XCTEST="$$bundle" ./gradlew :hawk-net:testDebugUnitTest --tests '*SwiftInteropTest' --rerun
