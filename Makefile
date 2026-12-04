.PHONY: up down test lab-1 lab-2 lab-3

up:
	docker compose up -d --build

down:
	docker compose down

test:
	mvn -f api/pom.xml test

lab-1:
	docker compose down -v
	docker compose up -d --build --wait
	@echo "Checking liveness probe (/health/live)..."
	@live_body=$$(curl -fsS http://localhost:8080/health/live); \
		echo "$$live_body"; \
		echo "$$live_body" | grep -q '"status":"UP"' || (echo "Liveness check failed" && exit 1)
	@echo "Checking readiness probe (/health/ready)..."
	@ready_body=$$(curl -fsS http://localhost:8080/health/ready); \
		echo "$$ready_body"; \
		echo "$$ready_body" | grep -q '"status":"UP"' || (echo "Readiness status not UP" && exit 1); \
		echo "$$ready_body" | grep -q '"db"' || (echo "Readiness missing db component" && exit 1); \
		echo "$$ready_body" | grep -q '"redis"' || (echo "Readiness missing redis component" && exit 1)
	@echo "Running full API test suite..."
	$(MAKE) test
	@echo "Lab 1 verification passed!"

lab-2:
	docker compose down -v
	docker compose up -d --build --wait
	@echo "Checking public liveness probe (/health/live)..."
	@live_body=$$(curl -fsS http://localhost:8080/health/live); \
		echo "$$live_body"; \
		echo "$$live_body" | grep -q '"status":"UP"' || (echo "Liveness check failed" && exit 1)
	@echo "Checking public readiness probe (/health/ready)..."
	@ready_body=$$(curl -fsS http://localhost:8080/health/ready); \
		echo "$$ready_body"; \
		echo "$$ready_body" | grep -q '"status":"UP"' || (echo "Readiness status not UP" && exit 1); \
		echo "$$ready_body" | grep -q '"db"' || (echo "Readiness missing db component" && exit 1); \
		echo "$$ready_body" | grep -q '"redis"' || (echo "Readiness missing redis component" && exit 1)
	@echo "Verifying protected route fails closed without JWT (/lots -> 401)..."
	@unauth_status=$$(curl -sS -o /dev/null -w '%{http_code}' http://localhost:8080/lots); \
		echo "GET /lots (unauthenticated) -> HTTP $$unauth_status"; \
		[ "$$unauth_status" = "401" ] || (echo "Expected 401 on unauthenticated GET /lots, got $$unauth_status" && exit 1)
	@echo "Running full Lab 1 + Lab 2 API test suite..."
	$(MAKE) test
	@echo "Lab 2 verification passed!"

lab-3:
	docker compose down -v
	docker compose up -d --build --wait
	@echo "Checking readiness probe (/health/ready)..."
	@ready_body=$$(curl -fsS http://localhost:8080/health/ready); \
		echo "$$ready_body"; \
		echo "$$ready_body" | grep -q '"status":"UP"' || (echo "Readiness status not UP" && exit 1)
	@echo "Running zero-downtime Expand-and-Contract verification..."
	./scripts/verify_zero_downtime_migration.sh
	@echo "Seeding 1M+ rows via scripts/seed_1m.sql..."
	docker compose exec -T postgres psql -U app -d flashdrop -v ON_ERROR_STOP=1 < scripts/seed_1m.sql
	@echo "Verifying V6 composite indexes are valid..."
	@idx_valid=$$(docker compose exec -T postgres psql -U app_runtime -d flashdrop -v ON_ERROR_STOP=1 -qtAc "SELECT count(*) FROM pg_index WHERE indexrelid::regclass::text IN ('idx_inventory_wh_sku_avail', 'idx_bids_lot_amount_created') AND indisvalid = true;"); \
		echo "Valid Lab 3 indexes: $$idx_valid/2"; \
		[ "$$idx_valid" = "2" ] || (echo "Expected 2 valid Lab 3 indexes, got $$idx_valid" && exit 1)
	@echo "Capturing EXPLAIN (ANALYZE, BUFFERS) for GET /lots/{id}/bids..."
	@bids_plan=$$(docker compose exec -T postgres psql -U app_runtime -d flashdrop -v ON_ERROR_STOP=1 -c "EXPLAIN (ANALYZE, BUFFERS) SELECT id, lot_id, dealer_id, amount_cents, created_at FROM bids WHERE lot_id = '22222222-2222-4222-8222-000000000001'::uuid ORDER BY amount_cents DESC, created_at ASC LIMIT 20;"); \
		echo "$$bids_plan"; \
		echo "$$bids_plan" | grep -q "Index Scan using idx_bids_lot_amount_created" || (echo "Expected Index Scan using idx_bids_lot_amount_created" && exit 1); \
		! echo "$$bids_plan" | grep -qE "Seq Scan|Sort" || (echo "Unexpected Seq Scan or Sort in bids plan" && exit 1)
	@echo "Capturing EXPLAIN (ANALYZE, BUFFERS) for batched POST /availability..."
	@avail_plan=$$(docker compose exec -T postgres psql -U app_runtime -d flashdrop -v ON_ERROR_STOP=1 -c "EXPLAIN (ANALYZE, BUFFERS) SELECT sku_id, available_qty FROM inventory_items WHERE warehouse_id = 'WH-01' AND sku_id = ANY(ARRAY['00000000-0000-4000-8000-000000000001'::uuid,'00000000-0000-4000-8000-000000000015'::uuid,'00000000-0000-4000-8000-000000000029'::uuid,'00000000-0000-4000-8000-00000000003d'::uuid,'00000000-0000-4000-8000-000000000051'::uuid,'00000000-0000-4000-8000-000000000065'::uuid,'00000000-0000-4000-8000-000000000079'::uuid,'00000000-0000-4000-8000-00000000008d'::uuid,'00000000-0000-4000-8000-0000000000a1'::uuid,'00000000-0000-4000-8000-0000000000b5'::uuid,'00000000-0000-4000-8000-0000000000c9'::uuid,'00000000-0000-4000-8000-0000000000dd'::uuid,'00000000-0000-4000-8000-0000000000f1'::uuid,'00000000-0000-4000-8000-000000000105'::uuid,'00000000-0000-4000-8000-000000000119'::uuid,'00000000-0000-4000-8000-00000000012d'::uuid,'00000000-0000-4000-8000-000000000141'::uuid,'00000000-0000-4000-8000-000000000155'::uuid,'00000000-0000-4000-8000-000000000169'::uuid,'00000000-0000-4000-8000-00000000017d'::uuid,'00000000-0000-4000-8000-000000000191'::uuid,'00000000-0000-4000-8000-0000000001a5'::uuid,'00000000-0000-4000-8000-0000000001b9'::uuid,'00000000-0000-4000-8000-0000000001cd'::uuid,'00000000-0000-4000-8000-0000000001e1'::uuid]);"); \
		echo "$$avail_plan"; \
		echo "$$avail_plan" | grep -q "Index Only Scan using idx_inventory_wh_sku_avail" || (echo "Expected Index Only Scan using idx_inventory_wh_sku_avail" && exit 1); \
		echo "$$avail_plan" | grep -q "Heap Fetches: 0" || (echo "Expected Heap Fetches: 0" && exit 1); \
		! echo "$$avail_plan" | grep -q "Seq Scan" || (echo "Unexpected Seq Scan in availability plan" && exit 1)
	@echo "Running full Lab 1-3 API Testcontainers suite..."
	$(MAKE) test
	@echo "Lab 3 verification passed!"
