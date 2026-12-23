# Seckill platform operations. Run `make help` for the target list.
SHELL := /usr/bin/env bash
COMPOSE := docker compose
PROFILE_OBS := --profile observability
PROFILE_LOAD := --profile loadtest

.DEFAULT_GOAL := help
.PHONY: help env up down restart ps logs build test test-lua smoke loadtest obs-up obs-down backup restore preheat-pending seed-demo clean

help: ## Show available targets
	@grep -E '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-18s\033[0m %s\n", $$1, $$2}'

env: ## Generate .env with random secrets (does not overwrite an existing .env)
	./scripts/init-env.sh

up: ## Build images and start the core stack (mysql, redis, kafka, api, worker, nginx)
	docker compose up -d --build

down: ## Stop and remove containers (volumes are kept)
	docker compose --profile observability --profile loadtest down

restart: ## Rebuild and restart api + worker only
	docker compose up -d --build api worker

ps: ## Show container status
	docker compose --profile observability ps

logs: ## Tail logs of api and worker
	docker compose logs -f --tail=200 api worker

build: ## Build the Maven artifacts locally (skip tests)
	mvn -B -ntp -DskipTests package

test: ## Run unit tests
	mvn -B -ntp test

test-lua: ## Run real-Redis Lua integration tests with a disposable local redis-server
	./scripts/test-lua.sh

smoke: ## Run end-to-end smoke test against the running stack
	python3 scripts/smoke_test.py

loadtest: ## Run k6 hot-path load test in the compose network (RATE=2000 DURATION=30s)
	./scripts/loadtest.sh

obs-up: ## Start Prometheus + Grafana alongside the core stack
	docker compose $(PROFILE_OBS) up -d

obs-down: ## Stop Prometheus + Grafana
	docker compose $(PROFILE_OBS) stop prometheus grafana

backup: ## Backup MySQL + Redis snapshot into ./backups/<timestamp>
	./scripts/backup.sh

restore: ## Restore a backup: make restore BACKUP=backups/<timestamp> [YES=1]
	@if [ -z "$(BACKUP)" ]; then echo "Usage: make restore BACKUP=backups/<timestamp> [YES=1]" >&2; exit 2; fi
	@ARG=""; if [ "$(YES)" = "1" ]; then ARG="--yes"; fi; ./scripts/restore.sh "$(BACKUP)" $$ARG

preheat-pending: ## Preheat every DRAFT activity (admin login + POST /admin/activities/preheat-pending)
	@set -euo pipefail; \
	ADMIN_USERNAME=$$(grep -E '^ADMIN_USERNAME=' .env | tail -n1 | cut -d= -f2- || true); ADMIN_USERNAME=$${ADMIN_USERNAME:-admin}; \
	ADMIN_PASSWORD=$$(grep -E '^ADMIN_PASSWORD=' .env | tail -n1 | cut -d= -f2- || true); \
	HTTP_PORT=$$(grep -E '^HTTP_PORT=' .env | tail -n1 | cut -d= -f2- || true); HTTP_PORT=$${HTTP_PORT:-80}; \
	BASE=$${BASE_URL:-http://localhost:$$HTTP_PORT}; \
	TOKEN=$$(ADMIN_USERNAME="$$ADMIN_USERNAME" ADMIN_PASSWORD="$$ADMIN_PASSWORD" python3 -c 'import json,os; print(json.dumps({"username": os.environ["ADMIN_USERNAME"], "password": os.environ["ADMIN_PASSWORD"]}))' \
	  | curl -fsS -X POST "$$BASE/user/login" -H 'Content-Type: application/json' -d @- \
	  | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["token"])'); \
	curl -fsS -X POST "$$BASE/admin/activities/preheat-pending" -H "Authorization: Bearer $$TOKEN"; echo

seed-demo: ## Show how to enable the demo seed (user1..user5 / 123456). Never in production!
	@echo "Demo seed is controlled by FLYWAY_LOCATIONS and only runs on first start of an empty DB."
	@echo "Set it in .env BEFORE the first 'docker compose up' on an empty DB:"
	@echo "  FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/seed"
	@echo "To re-seed later, wipe volumes ('docker compose down -v') and start again. Never enable in production."

clean: ## Remove local Maven build output
	mvn -B -ntp clean
