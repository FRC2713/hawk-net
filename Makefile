# Shortcuts only: each part keeps its own build tool.
.PHONY: test android firmware conformance site

test: conformance android firmware

android:
	cd android && ./gradlew testDebugUnitTest

# Host tests; see firmware/relay-node/README.md to build and flash the board.
firmware:
	$(MAKE) -C firmware/relay-node test

conformance:
	python3 conformance/tools/generate_vectors.py
	git diff --exit-code conformance/vectors

site:
	cd site && npm ci && npm run check && npm run build
