# Build and run the plugin in Docker: no local Java or Maven needed.
# Downloads are cached in the docker volume $(M2_VOLUME), so only the first run is slow.

MAVEN_IMAGE ?= maven:3.9-eclipse-temurin-21
M2_VOLUME   ?= ci-stability-m2
PORT        ?= 8080
# extra Maven flags, e.g. make build MVN_ARGS=-o (offline) or MVN_ARGS=-U (retry failed downloads)
MVN_ARGS    ?=
# make run DEBUG=1 (any target): show every download and full errors, to see what a build that seems to hang does
DEBUG       ?=
MVN_LOG     := $(if $(DEBUG),-e,-ntp)

# the version: the top "## x.y.z" heading of CHANGELOG.md (the only place it is written)
VERSION := $(shell awk '/^\#\# [0-9]+\.[0-9]+\.[0-9]+/ {print $$2; exit}' CHANGELOG.md)

TTY := $(shell [ -t 0 ] && echo -it)
MVN := docker run --rm $(TTY) -v $(M2_VOLUME):/root/.m2 -v "$(CURDIR)":/work -w /work $(MAVEN_IMAGE) \
	mvn -B $(MVN_LOG) -Daether.connector.http.retryHandler.count=5 -Drevision=$(VERSION) $(MVN_ARGS)

HPI := target/ci-stability-dashboard.hpi

# local testing on real data (make run DB=... CASC=...): the store and the configuration of a running instance
DB         ?=
CASC       ?=
LOCAL_CASC := work/casc/ci-stability.yml
# make fetch: where the downloaded store goes
OUT        ?= ci-stability.db

.PHONY: help version build fast test format run import casc fetch deps clean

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

run: ## local Jenkins with the plugin: http://localhost:$(PORT)/jenkins/ci-stability/ (Ctrl+C stops); on real data: make run DB=exported.db CASC=ci-stability.yml
	@if [ -n "$(DB)" ]; then $(MAKE) --no-print-directory import DB="$(DB)"; fi
	@if [ -n "$(CASC)" ]; then $(MAKE) --no-print-directory casc CASC="$(CASC)"; fi
	@if [ -f $(LOCAL_CASC) ]; then echo "configuration: $(LOCAL_CASC) (make clean removes it)"; fi
	docker run --rm -it -p $(PORT):8080 -v $(M2_VOLUME):/root/.m2 -v "$(CURDIR)":/work -w /work \
		$$([ -f $(LOCAL_CASC) ] && echo "-e CASC_JENKINS_CONFIG=/work/$(LOCAL_CASC)") $(MAVEN_IMAGE) \
		mvn $(MVN_LOG) -Daether.connector.http.retryHandler.count=5 -Drevision=$(VERSION) $(MVN_ARGS) hpi:run -Dhost=0.0.0.0 -Dport=8080

import: ## load an exported store into the make-run Jenkins: make import DB=~/Downloads/ci-stability-YYYYMMDD.db (stop make run first)
	@test -n "$(DB)" || { echo "usage: make import DB=path/to/exported.db"; exit 1; }
	@test -f "$(DB)" || { echo "no such file: $(DB)"; exit 1; }
	mkdir -p work/ci-stability
	rm -f work/ci-stability/stats.db-wal work/ci-stability/stats.db-shm
	cp "$(DB)" work/ci-stability/stats.db
	@echo "imported; start it with: make run"

casc: ## an instance's ciStability YAML for the make-run Jenkins, without chat connections and notify targets: make casc CASC=path/to/ci-stability.yml
	@test -n "$(CASC)" || { echo "usage: make casc CASC=path/to/ci-stability.yml"; exit 1; }
	@test -f "$(CASC)" || { echo "no such file: $(CASC)"; exit 1; }
	@mkdir -p $(dir $(LOCAL_CASC))
	@awk -f dev/local-casc.awk "$(CASC)" > $(LOCAL_CASC)
	@echo "$(LOCAL_CASC): $(CASC) without connections and notify (a local Jenkins posts no alerts)"

fetch: ## download the store of a running instance: make fetch URL=https://jenkins.example.com [OUT=ci-stability.db], an administrator's JENKINS_USER and JENKINS_TOKEN in the environment
	@test -n "$(URL)" || { echo "usage: JENKINS_USER=... JENKINS_TOKEN=... make fetch URL=https://jenkins.example.com [OUT=$(OUT)]"; exit 1; }
	@test -n "$$JENKINS_USER" && test -n "$$JENKINS_TOKEN" || { echo "set JENKINS_USER and JENKINS_TOKEN (an API token of an administrator)"; exit 1; }
	curl -fSL --user "$$JENKINS_USER:$$JENKINS_TOKEN" -o "$(OUT)" "$(URL:/=)/ci-stability/export"
	@ls -lh "$(OUT)"
	@echo "run it with: make run DB=$(OUT) CASC=path/to/ci-stability.yml"

deps: ## plugin dependencies declared by the built .hpi (compare with the target Jenkins)
	@unzip -p $(HPI) META-INF/MANIFEST.MF | tr -d '\r' | sed -e ':a' -e 'N' -e '$$!ba' -e 's/\n //g' \
		| grep -E '^(Jenkins-Version|Plugin-Dependencies)' | sed 's/,/\n    /g'

clean: ## remove target/ and the local Jenkins home of make run (work/)
	$(MVN) clean
	rm -rf work
