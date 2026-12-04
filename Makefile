# Build and run the plugin in Docker: no local Java or Maven needed.
# Downloads are cached in the docker volume $(M2_VOLUME), so only the first run is slow.

MAVEN_IMAGE ?= maven:3.9-eclipse-temurin-21
M2_VOLUME   ?= ci-stability-m2
PORT        ?= 8080
# extra Maven flags, e.g. make build MVN_ARGS=-o (offline) or MVN_ARGS=-U (retry failed downloads)
MVN_ARGS    ?=

# the version: the top "## x.y.z" heading of CHANGELOG.md (the only place it is written)
VERSION := $(shell awk '/^\#\# [0-9]+\.[0-9]+\.[0-9]+/ {print $$2; exit}' CHANGELOG.md)

TTY := $(shell [ -t 0 ] && echo -it)
MVN := docker run --rm $(TTY) -v $(M2_VOLUME):/root/.m2 -v "$(CURDIR)":/work -w /work $(MAVEN_IMAGE) \
	mvn -B -ntp -Daether.connector.http.retryHandler.count=5 -Drevision=$(VERSION) $(MVN_ARGS)

HPI := target/ci-stability-dashboard.hpi

.PHONY: help version build fast test format run import deps clean

help: ## list targets
	@grep -E '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  make %-8s %s\n", $$1, $$2}'

version: ## the version, from the top "## x.y.z" of CHANGELOG.md
	@echo $(VERSION)

build: ## format, compile, test, SpotBugs -> target/ci-stability-dashboard.hpi
	$(MVN) spotless:apply verify
	@ls -lh $(HPI)

fast: ## package without tests and checks (quick .hpi for a manual upload)
	$(MVN) spotless:apply package -DskipTests -Dspotbugs.skip -Djenkins.test.skip
	@ls -lh $(HPI)

test: ## run the tests only
	$(MVN) test

format: ## apply the code formatting (Spotless)
	$(MVN) spotless:apply

run: ## local Jenkins with the plugin: http://localhost:$(PORT)/jenkins/ci-stability/ (Ctrl+C stops)
	docker run --rm -it -p $(PORT):8080 -v $(M2_VOLUME):/root/.m2 -v "$(CURDIR)":/work -w /work $(MAVEN_IMAGE) \
		mvn -ntp -Drevision=$(VERSION) $(MVN_ARGS) hpi:run -Dhost=0.0.0.0 -Dport=8080

import: ## load an exported store into the make-run Jenkins: make import DB=~/Downloads/ci-stability-YYYYMMDD.db (stop make run first)
	@test -n "$(DB)" || { echo "usage: make import DB=path/to/exported.db"; exit 1; }
	@test -f "$(DB)" || { echo "no such file: $(DB)"; exit 1; }
	mkdir -p work/ci-stability
	rm -f work/ci-stability/stats.db-wal work/ci-stability/stats.db-shm
	cp "$(DB)" work/ci-stability/stats.db
	@echo "imported; start it with: make run"

deps: ## plugin dependencies declared by the built .hpi (compare with the target Jenkins)
	@unzip -p $(HPI) META-INF/MANIFEST.MF | tr -d '\r' | sed -e ':a' -e 'N' -e '$$!ba' -e 's/\n //g' \
		| grep -E '^(Jenkins-Version|Plugin-Dependencies)' | sed 's/,/\n    /g'

clean: ## remove target/ and the local Jenkins home of make run (work/)
	$(MVN) clean
	rm -rf work
